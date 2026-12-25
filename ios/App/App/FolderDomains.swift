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

    enum Standing { case there, gone, unknown }

    /// ⚠ `unknown`: iOS did not say. That is not `gone`.
    static func standing(_ domain: NSFileProviderDomain) async -> Standing {
        guard let all = try? await NSFileProviderManager.domains() else { return .unknown }
        guard all.contains(where: { $0.identifier == domain.identifier }) else { return .gone }
        guard let manager = NSFileProviderManager(for: domain) else { return .unknown }
        do { try await manager.signalEnumerator(for: .workingSet) } catch let error as NSError {
            // Listed, and nothing behind it: providerNotFound, providerDomainNotFound.
            if error.domain == NSFileProviderErrorDomain, [-2001, -2013].contains(error.code) { return .gone }
        }
        return .there
    }

    /// Right after the app is installed iOS may not know its extension yet. ⚠ And after an update
    /// it drops the old extension only when that is next used, along with a place added just
    /// before: one that was added is looked at again. Adding takes nothing away, also where the
    /// place is there.
    static func add(_ domain: NSFileProviderDomain, tries: Int = 8) async throws {
        for attempt in 1... {
            do {
                try await NSFileProviderManager.add(domain)
                for _ in 0..<5 {
                    try await Task.sleep(nanoseconds: 1_000_000_000)
                    let now = await standing(domain)
                    if now == .there { return }
                    if now == .gone { throw NSError(domain: NSFileProviderErrorDomain, code: -2001) }
                }
                return // iOS took it, and does not say more.
            } catch {
                AppGroup.log.error("folder: not added: \((error as NSError).domain, privacy: .public) \((error as NSError).code)")
                if attempt == tries || error is CancellationError { throw error }
                try await Task.sleep(nanoseconds: 3_000_000_000)
            }
        }
    }

    /// A place was put back: its name, and whether its files are fetched.
    static let back = Notification.Name("FilexPlaceBack")

    /// Which places are being taken away, and how often one was put back since the app started.
    private final class Care: @unchecked Sendable {
        private let lock = NSLock()
        private var leaving: [NSFileProviderDomainIdentifier: Int] = [:]
        private var turns: [NSFileProviderDomainIdentifier: Int] = [:]
        private var busy = false

        private func alone<T>(_ work: () -> T) -> T { lock.lock(); defer { lock.unlock() }; return work() }
        func leaves(_ id: NSFileProviderDomainIdentifier, _ now: Bool) { alone { leaving[id, default: 0] += now ? 1 : -1 } }
        func isLeaving(_ id: NSFileProviderDomainIdentifier) -> Bool { alone { leaving[id, default: 0] > 0 } }
        /// False once it has had its turns: iOS that drops it each time is not asked for ever.
        func turn(_ id: NSFileProviderDomainIdentifier) -> Bool { alone { turns[id, default: 0] += 1; return turns[id, default: 0] <= 3 } }
        func start() -> Bool { alone { if busy { return false }; busy = true; return true } }
        func stop() { alone { busy = false } }
    }
    private static let care = Care()

    private static func takeAway(_ domain: NSFileProviderDomain) async throws {
        do {
            _ = try await NSFileProviderManager.remove(domain, mode: .removeAll)
        } catch let error as NSError where error.domain == NSFileProviderErrorDomain { /* It was not there. */ }
    }

    /// Puts back the places that are written down here and that iOS no longer has.
    static func mend(adding: (NSFileProviderDomain) async throws -> Void = { try await FolderDomains.add($0, tries: 3) }) async {
        guard care.start() else { return }
        defer { care.stop() }
        guard let book = try? KeptFolders.shelf().written() else { return }
        // Without a key it is still being made, or being let go.
        for folder in book.folders where SharedKeychain.load(folder.keyName) != nil {
            await putBack(domain(folder, among: book.folders), fetched: true, adding) { $0.folders.contains { $0.pinId == folder.pinId } }
        }
        for place in book.places where !FilexNativePlugin.isLocked(place.account) && place.storages.contains(where: { SharedKeychain.load($0.keyName) != nil }) {
            await putBack(domain(place, among: book.places), fetched: false, adding) { $0.places.contains { $0.number == place.number } }
        }
    }

    /// Whether the book was read and does not have it. ⚠ A book that cannot be read says nothing.
    static func isDropped(_ shelf: Shelf<KeptFolders>?, _ isWanted: (KeptFolders) -> Bool) -> Bool {
        guard let book = try? shelf?.written() else { return false }
        return !isWanted(book)
    }

    private static func putBack(_ domain: NSFileProviderDomain, fetched: Bool, _ adding: (NSFileProviderDomain) async throws -> Void,
                                _ isWanted: (KeptFolders) -> Bool) async {
        let id = domain.identifier
        guard await standing(domain) == .gone else { return }
        // Not for the moment in which iOS changes the extension for the updated one.
        try? await Task.sleep(nanoseconds: 3_000_000_000)
        guard !care.isLeaving(id), let book = try? KeptFolders.shelf().written(), isWanted(book), await standing(domain) == .gone, care.turn(id) else { return }
        AppGroup.log.error("folder: its place was gone, and is put back")
        // An error does not say that iOS did not add it.
        let added: Bool
        do { try await adding(domain); added = true } catch { added = false }
        // Let go meanwhile: it goes again. ⚠ Only then: removing deletes the copies here.
        if care.isLeaving(id) || isDropped(try? KeptFolders.shelf(), isWanted) {
            try? await takeAway(domain)
            return
        }
        guard added, await isOff(domain) else { return }
        await MainActor.run { NotificationCenter.default.post(name: back, object: nil, userInfo: ["name": domain.displayName, "fetched": fetched]) }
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
        await mend()
        guard let book = try? KeptFolders.shelf().read() else { return }
        for folder in book.folders { await wake(folder) }
        for place in book.places { await wake(place) }
        await FolderFiller.shared.fillAll()
    }

    static func wake(_ place: ServerPlace) async {
        try? await NSFileProviderManager(for: domain(place, among: []))?.signalEnumerator(for: .workingSet)
    }

    /// Changes made in the Files app that are not on the server yet. ⚠ nil: it could not be told,
    /// and that is not none: what still waits goes with the place.
    static func pending(_ folder: KeptFolder) async -> Int? {
        await pending(domain(folder, among: []), used: (try? FolderSession.shelf(folder.pinId).written())?.listed ?? true)
    }

    static func pending(_ place: ServerPlace) async -> Int? {
        await pending(domain(place, among: []), used: (try? FolderSession.shelf(place).written())?.listed ?? true)
    }

    /// `used`: false for a place iOS never asked anything of, so nothing was changed there.
    private static func pending(_ domain: NSFileProviderDomain, used: Bool) async -> Int? {
        if await standing(domain) == .gone { return 0 }
        if !used, await isOff(domain) { return 0 }
        let seen = await FolderFiller.unsent(domain)
        let named = seen.isComplete ? nil : await listed(domain)
        AppGroup.log.notice("folder: not sent yet: its files say \(seen.count), complete \(seen.isComplete), iOS lists \(named ?? -1)")
        return waiting(listed: named, seen: seen)
    }

    /// What a complete look at the files found is the answer. iOS's own list comes late, and still names
    /// files the server has had for a while: it counts only where the look was not complete, and none
    /// in it says nothing. ⚠ The price: a rename or a deletion that has not reached the server is in no
    /// file, so it is not asked about when the place goes.
    static func waiting(listed: Int?, seen: FolderFiller.Seen) -> Int? {
        if seen.isComplete { return seen.count }
        let most = max(listed ?? 0, seen.count)
        return most > 0 ? most : nil
    }

    /// Several places together: what is known to wait, and nil when that is nothing and one could not tell.
    static func together(_ each: [Int?]) -> Int? {
        let sum = each.reduce(0) { $0 + ($1 ?? 0) }
        return sum > 0 || !each.contains(nil) ? sum : nil
    }

    static func pending(folders: [KeptFolder], places: [ServerPlace]) async -> Int? {
        await withTaskGroup(of: Int?.self) { group in
            for folder in folders { group.addTask { await pending(folder) } }
            for place in places { group.addTask { await pending(place) } }
            var each: [Int?] = []
            for await one in group { each.append(one) }
            return together(each)
        }
    }

    private static func listed(_ domain: NSFileProviderDomain) async -> Int? {
        guard let manager = NSFileProviderManager(for: domain), let answer = await pendingItems(manager) else { return nil }
        var waits = 0, untold = 0
        for item in answer {
            var file: Bool?
            // One by one through iOS: not for a whole library.
            if item.isUploaded == nil, untold < 200 {
                untold += 1
                file = (try? await manager.getUserVisibleURL(for: item.itemIdentifier)).flatMap(FolderFiller.isSent)
            }
            if isOnlyHere(listed: item.isUploaded, file: file) { waits += 1 }
        }
        if !answer.isEmpty { AppGroup.log.notice("folder: iOS lists \(answer.count), \(waits) not on the server, \(untold) without saying") }
        return waits
    }

    /// iOS's own list of what waits; nil when it gives none.
    static func pendingItems(_ manager: NSFileProviderManager) async -> [NSFileProviderItem]? {
        let count = PendingCount()
        let set = manager.enumeratorForPendingItems()
        set.enumerateItems(for: count, startingAt: NSFileProviderPage(NSFileProviderPage.initialPageSortedByName as Data))
        let answer = await count.value(within: 5)
        withExtendedLifetime(set) {}
        return answer
    }

    /// ⚠ iOS's list also names what changed on the server and has not come to this phone yet: that is not
    /// something only this phone has. What nobody says anything of counts as only here.
    static func isOnlyHere(listed: Bool?, file: Bool?) -> Bool { !(listed ?? file ?? false) }

    private final class PendingCount: NSObject, NSFileProviderEnumerationObserver, @unchecked Sendable {
        private enum Answer { case none, told([NSFileProviderItem]?) }
        private var items: [NSFileProviderItem] = []
        private let lock = NSLock()
        private var waiting: CheckedContinuation<[NSFileProviderItem]?, Never>?
        private var answer = Answer.none

        func didEnumerate(_ updatedItems: [NSFileProviderItemProtocol]) { lock.lock(); items += updatedItems; lock.unlock() }
        func finishEnumerating(upTo nextPage: NSFileProviderPage?) { end(told: true) }
        func finishEnumeratingWithError(_ error: Error) {
            AppGroup.log.error("folder: iOS does not list what waits: \((error as NSError).domain, privacy: .public) \((error as NSError).code)")
            end(told: false)
        }

        private func end(told: Bool) {
            lock.lock()
            if case .told = answer { lock.unlock(); return }
            let said = told ? items : nil
            answer = .told(said)
            let done = waiting
            waiting = nil
            lock.unlock()
            done?.resume(returning: said)
        }

        func value(within seconds: Double) async -> [NSFileProviderItem]? {
            await withCheckedContinuation { continuation in
                lock.lock()
                if case .told(let said) = answer { lock.unlock(); continuation.resume(returning: said); return }
                waiting = continuation
                lock.unlock()
                DispatchQueue.global().asyncAfter(deadline: .now() + seconds) { self.end(told: false) }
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

    /// Whether the server turns the key under that name down, or this phone has none.
    /// ⚠ A Keychain or a server out of reach says nothing about the key.
    static func isRefused(_ name: String, server: String) async -> Bool {
        let found: Data?
        do { found = try SharedKeychain.find(name) } catch { return false }
        guard let key = found else { return true }
        return await ServerClient(server: server, token: String(decoding: key, as: UTF8.self)).isRefused()
    }

    /// A new key in the place of one the server no longer accepts, under its name: a password
    /// change that signs the phones out ends every one. `write` notes its number, and says false
    /// when nothing needs the key any more. True when there is a new one. `replacing`: also one that
    /// still works, which ends then.
    static func renewKey(_ name: String, _ use: String, verbs: String, folder: String, days: Int? = nil, device: String, replacing: Bool = false,
                         _ session: FilexNativePlugin.Session, since: Int, _ write: (Int64?) throws -> Bool) async throws -> Bool {
        let was = SharedKeychain.load(name)
        if !replacing { guard await isRefused(name, server: session.server) else { return false } }
        let key = try await ServerClient(server: session.server, token: session.token)
            .mint(label: KeyLabel.make(use, device: device, folder: folder), verbs: verbs, folder: folder, days: days)
        let isKept = try await keep(key, session, since: since) { () -> Bool in
            // Renewed by another call meanwhile: that one stands.
            guard SharedKeychain.load(name) == was, try write(key.id) else { return false }
            try SharedKeychain.save(Data(key.token.utf8), as: name)
            return true
        }
        if !isKept { await giveBack(key, session) } else if replacing, let was {
            await end(server: session.server, token: String(decoding: was, as: UTF8.self), keyId: nil, accountToken: nil)
        }
        return isKept
    }

    /// New keys for the storages whose key the server no longer accepts. The place stays as it
    /// is: taking it out would delete what was changed there and is not sent yet.
    private static func renewKeys(_ place: ServerPlace, of names: [String], device: String, _ session: FilexNativePlugin.Session, since: Int) async throws -> ServerPlace {
        let number = place.number
        var isRenewed = false
        for storage in place.storages where names.contains(storage.name) {
            do {
                let isNew = try await renewKey(storage.keyName, "files", verbs: "read,write,delete", folder: storage.name + "://", device: device, session, since: since) { id in
                    try KeptFolders.shelf().change { (book: inout KeptFolders) -> Bool in
                        guard var now = book.places.first(where: { $0.number == number }),
                              let at = now.storages.firstIndex(where: { $0.keyName == storage.keyName }) else { return false }
                        now.storages[at].keyId = id
                        book.put(now)
                        return true
                    }
                }
                if isNew { isRenewed = true }
            } catch ServerError.forbidden { /* Not this one; the others go on. */ }
        }
        guard isRenewed else { return place }
        try? await NSFileProviderManager(for: domain(place, among: []))?.signalErrorResolved(NSFileProviderError(.notAuthenticated))
        await wake(place)
        return try KeptFolders.shelf().current().places.first { $0.number == number } ?? place
    }

    /// A key that works for each storage the server has now; those of storages that are gone end.
    static func fit(_ place: ServerPlace, _ session: FilexNativePlugin.Session, since: Int) async throws -> ServerPlace {
        let client = ServerClient(server: session.server, token: session.token)
        let names = try await client.storages()
        let device = await MainActor.run { FilexNativePlugin.deviceName }
        var place = place
        place = try await renewKeys(place, of: names, device: device, session, since: since)
        if names == place.storages.map(\.name) { return place }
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
        let domain = Self.domain(place, among: [])
        care.leaves(domain.identifier, true)
        defer { care.leaves(domain.identifier, false) }
        try await takeAway(domain)
        var outcomes: [ServerClient.Revocation] = []
        for storage in place.storages {
            outcomes.append(await revoke(server: place.server, key: storage.keyName, keyId: storage.keyId, accountToken: accountToken))
        }
        try KeptFolders.shelf().change { $0.dropPlace(place.number) }
        try? FolderSession.shelf(place).remove()
        return outcomes
    }

    /// Signed out with changes that are only here: the place stays with them, and without its key. ⚠ iOS
    /// has no way to hide it for a while, and taking it out would delete them.
    static func leave(_ folder: KeptFolder, accountToken: String?) async throws -> ServerClient.Revocation {
        await FolderFiller.shared.stop(folder.pinId)
        let outcome = await revoke(server: folder.server, key: folder.keyName, keyId: folder.keyId, accountToken: accountToken)
        try KeptFolders.shelf().change { $0.edit(folder.pinId) { $0.keyId = nil; $0.again = true; $0.status = "auth_required" } }
        return outcome
    }

    static func leave(_ place: ServerPlace, accountToken: String?) async -> [ServerClient.Revocation] {
        var outcomes: [ServerClient.Revocation] = []
        for storage in place.storages {
            outcomes.append(await revoke(server: place.server, key: storage.keyName, keyId: storage.keyId, accountToken: accountToken))
        }
        return outcomes
    }

    static func remove(_ folder: KeptFolder, accountToken: String?) async throws -> ServerClient.Revocation {
        await FolderFiller.shared.stop(folder.pinId)
        let domain = Self.domain(folder, among: [])
        care.leaves(domain.identifier, true)
        defer { care.leaves(domain.identifier, false) }
        try await takeAway(domain)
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
            // One with changes that are only there stays beside the new one.
            for inner in absorbed {
                if await FolderDomains.pending(inner) == 0 { _ = try? await FolderDomains.remove(inner, accountToken: session.token) }
            }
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
            try KeptFolders.shelf().change { $0.edit(folder.pinId) { $0.keyId = key.id; $0.again = nil; $0.status = "queued" } }
        }
    }

    /// The lock covers the app. iOS has no way to take a folder out of the
    /// Files app for a while without deleting its copy, so it is said first.
    private func agreesToOpenFolder() async -> Bool {
        await agrees(AppGroup.say("lock_folders_title", "The lock does not cover kept folders", "Kilit, saklanan klasörleri kapsamaz"),
                     AppGroup.say("lock_folders_text", "This folder will be in the Files app, where anyone who can unlock this phone can open it.",
                                  "Bu klasör Dosyalar uygulamasında görünür; bu telefonun kilidini açabilen herkes onu açabilir."),
                     yes: AppGroup.say("keep_folder", "Keep on phone", "Telefonda sakla"))
    }

    /// The account is behind the lock now, and its place in the Files app is not. Asked again when it is opened next.
    private func agreesToLoseChanges() async -> Bool {
        await agrees(AppGroup.say("lock_place_title", "Take the server out of the Files app?", "Sunucu, Dosyalar uygulamasından çıkarılsın mı?"),
                     AppGroup.say("lock_place_text", "This account is behind the lock now, and the lock does not cover the Files app. Changes made there may not be on the server yet: they are lost when it is taken out.",
                                  "Bu hesap artık kilidin arkasında, kilit ise Dosyalar uygulamasını kapsamaz. Orada yapılan değişiklikler henüz sunucuda olmayabilir: çıkarınca kaybolur."),
                     yes: AppGroup.say("lock_place_yes", "Take out anyway", "Yine de çıkar"), destroys: true)
    }

    @MainActor
    private func agrees(_ title: String, _ text: String, yes: String, destroys: Bool = false) async -> Bool {
        guard let host = bridge?.viewController, host.presentedViewController == nil else { return false }
        return await withCheckedContinuation { answer in
            let alert = UIAlertController(title: title, message: text, preferredStyle: .alert)
            alert.addAction(UIAlertAction(title: AppGroup.say("cancel", "Cancel", "Vazgeç"), style: .cancel) { _ in answer.resume(returning: false) })
            alert.addAction(UIAlertAction(title: yes, style: destroys ? .destructive : .default) { _ in answer.resume(returning: true) })
            host.present(alert, animated: true)
        }
    }

    // --- the whole server ----------------------------------------------

    /// ⚠ Not for an account behind the lock: iOS has no way to hide a place for a while.
    private func filesApp(_ account: String) throws -> [String: Any] {
        ["supported": !Self.isLocked(account), "enabled": try KeptFolders.shelf().current().places.contains { $0.account == account }]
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
                let mine = try shelf.current().places.filter { $0.account == session.account }
                if call.getBool("discard") != true {
                    let waiting = await FolderDomains.pending(folders: [], places: mine)
                    if waiting != 0 { return try filesApp(session.account).merging(Self.said(waiting)) { $1 } }
                }
                var outcomes: [ServerClient.Revocation] = []
                for place in mine { outcomes += try await FolderDomains.remove(place, accountToken: session.token) }
                return try filesApp(session.account).merging(["keysLeft": outcomes.contains { $0 != .revoked }]) { $1 }
            }
            if Self.isLocked(session.account) { throw ServerError.because("locked") }
            return try await showServer(session, since: since)
        }
    }

    func showServer(_ session: Session, since: Int) async throws -> [String: Any] {
        let shelf = try KeptFolders.shelf()
        let isThere = try shelf.current().places.contains { $0.account == session.account }
        let place = try shelf.change { $0.place(account: session.account, server: session.server) }
        let domain = FolderDomains.domain(place, among: shelf.read().places)
        do {
            _ = try await FolderDomains.fit(place, session, since: since)
            try await FolderDomains.add(domain)
            try SignOuts.shared.keep(session.account, since: since) {}
        } catch {
            // ⚠ One that was there stays: taking it out deletes what is not sent yet.
            if isThere, !(error is SignOuts.Gone) { throw error }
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
            if Self.isLocked(session.account) {
                if await FolderDomains.pending(place) != 0, !(await agreesToLoseChanges()) {
                    // They can be sent then, also those of before a sign-out: it goes when it is opened next.
                    if let now = try? await FolderDomains.fit(place, session, since: since) { await FolderDomains.wake(now) }
                    return
                }
                _ = try? await FolderDomains.remove(place, accountToken: session.token)
                return
            }
            if let now = try? await FolderDomains.fit(place, session, since: since), now != place { await FolderDomains.wake(now) }
        }
    }

    /// New keys for the kept folders after a sign-in: what waited in them goes on.
    func renewKeptFolders() {
        guard let session else { return }
        let since = SignOuts.shared.count(session.account)
        Task { await renewKeptFolders(session, since: since) }
    }

    func renewKeptFolders(_ session: Session, since: Int) async {
        let device = await MainActor.run { Self.deviceName }
        for folder in ((try? KeptFolders.shelf().read().folders) ?? []) where folder.account == session.account && folder.again == true {
            do {
                let isNew = try await FolderDomains.renewKey(folder.keyName, "sync", verbs: "read,write,delete", folder: folder.path,
                                                             device: device, replacing: true, session, since: since) { id in
                    try KeptFolders.shelf().change { (book: inout KeptFolders) -> Bool in
                        guard book.folders.contains(where: { $0.pinId == folder.pinId }) else { return false }
                        book.edit(folder.pinId) { $0.keyId = id; $0.again = nil; $0.status = "queued" }
                        return true
                    }
                }
                guard isNew else { continue }
                try? await FolderDomains.manager(folder)?.signalErrorResolved(NSFileProviderError(.notAuthenticated))
                await FolderDomains.wake(folder)
            } catch {
                // It says that it has no key and offers the same; tried again when the account is opened next.
                AppGroup.log.error("folder: no new key: \((error as NSError).domain, privacy: .public) \((error as NSError).code)")
            }
        }
    }

    private func askToTurnOn(_ folder: KeptFolder) { askToTurnOn(folder.name, fetched: true) }

    @objc func placeIsBack(_ note: Notification) {
        guard let name = note.userInfo?["name"] as? String else { return }
        askToTurnOn(name, fetched: note.userInfo?["fetched"] as? Bool ?? false)
    }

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
                if waiting != 0 { return (["removed": false] as [String: Any]).merging(Self.said(waiting)) { $1 } }
            }
            let outcome = try await FolderDomains.remove(folder, accountToken: call.getString("token"))
            return ["removed": true, "revoked": outcome.rawValue]
        }
    }

    /// A number of changes that wait, as the page knows it.
    private static func said(_ waiting: Int?) -> [String: Any] { ["uploads": waiting ?? 0, "unknown": waiting == nil] }

    @objc func unsentChanges(_ call: CAPPluginCall) {
        answer(call) {
            let account = call.getString("account"), book = try KeptFolders.shelf().written()
            let waiting = await FolderDomains.pending(folders: book.folders.filter { $0.account == account }, places: book.places.filter { $0.account == account })
            let queued = await UploadRunner.shared.waiting(account)
            return ["uploads": waiting ?? 0, "queued": queued ?? 0, "unknown": waiting == nil || queued == nil]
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
            let done = await signOut(account, token: call.getString("token"), keep: call.getBool("keep") ?? false)
            return ["revoked": done.revoked, "left": done.left]
        }
    }

    /// The accounts with something here, as the page names them. It knows which are signed out.
    @objc func leftBehind(_ call: CAPPluginCall) {
        answer(call) {
            let book = try KeptFolders.shelf().written()
            let queued = await UploadRunner.shared.accounts()
            return ["accounts": Array(Set(book.folders.map(\.account) + book.places.map(\.account) + queued)).sorted()]
        }
    }

    /// `keep`: ⚠ not what only this phone has. Files that wait and places with changes stay, without
    /// a key, until the same account signs in or the person deletes them (this again, without `keep`).
    func signOut(_ account: String, token: String?, keep: Bool = false) async -> (revoked: Int, left: Int) {
        // From here on nothing that is still being made for the account is written down.
        SignOuts.shared.begin(account)
        defer { SignOuts.shared.end(account) }
        var outcomes: [ServerClient.Revocation] = []
        let book = try? KeptFolders.shelf().written()
        // What cannot be taken away does not keep the rest: its keys end all the same, and it counts as left.
        if book == nil { outcomes.append(.failed) }
        for folder in book?.folders ?? [] where folder.account == account {
            do {
                // Not told is not "nothing waits".
                let stays = await keep ? FolderDomains.pending(folder) != 0 : false
                outcomes.append(try await stays ? FolderDomains.leave(folder, accountToken: token) : FolderDomains.remove(folder, accountToken: token))
            } catch {
                AppGroup.log.error("folder: not taken away: \((error as NSError).domain, privacy: .public) \((error as NSError).code)")
                _ = await FolderDomains.revoke(server: folder.server, key: folder.keyName, keyId: folder.keyId, accountToken: token)
                outcomes.append(.failed)
            }
        }
        for place in book?.places ?? [] where place.account == account {
            if keep, await FolderDomains.pending(place) != 0 {
                outcomes += await FolderDomains.leave(place, accountToken: token)
                continue
            }
            do { outcomes += try await FolderDomains.remove(place, accountToken: token) } catch {
                AppGroup.log.error("server: not taken away: \((error as NSError).domain, privacy: .public) \((error as NSError).code)")
                for storage in place.storages { _ = await FolderDomains.revoke(server: place.server, key: storage.keyName, keyId: storage.keyId, accountToken: token) }
                outcomes.append(.failed)
            }
        }
        if let outcome = await BackupRunner.shared.forget(account, token: token) { outcomes.append(outcome) }
        outcomes += await keep ? UploadRunner.shared.leave(account, token: token) : UploadRunner.shared.forget(account, token: token)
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
