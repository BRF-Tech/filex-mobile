import AVFoundation
import BackgroundTasks
import Capacitor
import Network
import PhotosUI
import UIKit
import UniformTypeIdentifiers

/// Work the person started that goes on when the app is left: iOS 26 shows
/// its progress and its Stop itself. False on an older iOS, or when the
/// system has no room now; then the work runs in the app.
enum KeepGoing {
    static func start(title: String, subtitle: String, work: @escaping (Progress) async -> Bool, stop: @escaping () async -> Void) -> Bool {
        guard #available(iOS 26.0, *) else { return false }
        let id = "sh.brf.filex.work." + UUID().uuidString
        let registered = BGTaskScheduler.shared.register(forTaskWithIdentifier: id, using: nil) { task in
            guard let task = task as? BGContinuedProcessingTask else { task.setTaskCompleted(success: false); return }
            Task { task.setTaskCompleted(success: await work(task.progress)) }
            task.expirationHandler = { Task { await stop() } }
        }
        guard registered else { return false }
        let request = BGContinuedProcessingTaskRequest(identifier: id, title: title, subtitle: subtitle)
        // Refused rather than queued: a queued one would seem to do nothing.
        request.strategy = .fail
        do { try BGTaskScheduler.shared.submit(request) } catch { return false }
        return true
    }
}

/// Uploads the person started. The copies and the list are kept in the app's
/// own folder, so what is left goes on at the next start; each folder's
/// uploads have a key of their own, held to it, without the right to delete.
struct UploadQueue: Codable {
    struct Row: Codable, Equatable {
        var id: String
        var account: String
        var server: String
        var folder: String
        var name: String
        var key: String
        var keyId: Int64?
    }
    var rows: [Row] = []
}

actor UploadRunner {
    static let shared = UploadRunner()
    static let changed = Notification.Name("filex.uploads")
    private var running: Task<Bool, Never>?
    /// Another place for the list and the files, for the tests.
    private let place: URL?

    init(in place: URL? = nil) { self.place = place }

    private func outbox() throws -> URL {
        let home = try place ?? FileManager.default.url(for: .applicationSupportDirectory, in: .userDomainMask, appropriateFor: nil, create: true)
        var box = home.appendingPathComponent("outbox", isDirectory: true)
        try FileManager.default.createDirectory(at: box, withIntermediateDirectories: true,
                                                attributes: [.protectionKey: FileProtectionType.completeUntilFirstUserAuthentication])
        var values = URLResourceValues()
        values.isExcludedFromBackup = true
        try box.setResourceValues(values)
        return box
    }
    private func shelf() throws -> Shelf<UploadQueue> { try Shelf("uploads", empty: UploadQueue(), in: place) }

    /// Takes the files over. Throws with nothing taken when they could not go there.
    func take(_ files: [URL], _ session: FilexNativePlugin.Session, to shown: String, device: String) async throws -> Int {
        let since = SignOuts.shared.count(session.account)
        let client = ServerClient(server: session.server, token: session.token)
        let folder = try await client.place(shown)
        let there: ServerClient.Folder
        do { there = try await client.look(folder) } catch ServerError.missing { throw ServerError.because("place") }
        if there.encrypted { throw ServerError.because("encrypted") }
        if there.readOnly { throw ServerError.forbidden }
        guard !files.isEmpty else { return 0 }
        let shelf = try self.shelf(), rows = try shelf.current().rows
        var made: (token: String, id: Int64?)?
        var key: (String, Int64?)?, isRenewed = false
        if let same = rows.first(where: { $0.account == session.account && $0.folder == folder })?.key {
            isRenewed = try await renew(same, session, since: since, device: device)
            // None of its files may be left by now: then it ended with them.
            key = try shelf.current().rows.first { $0.key == same }.map { ($0.key, $0.keyId) }
        }
        if key == nil {
            let minted = try await client.mint(label: KeyLabel.make("upload", device: device, folder: folder), verbs: "read,write", folder: folder, days: 30)
            key = ("upload." + UUID().uuidString, minted.id)
            made = minted
        }
        guard let key else { throw ServerError.failed(0) }
        do {
            try SignOuts.shared.keep(session.account, since: since) {
                if let made { try SharedKeychain.save(Data(made.token.utf8), as: key.0) }
                try put(files, session, folder: folder, key: key, on: shelf)
            }
        } catch {
            if let made {
                SharedKeychain.delete(key.0)
                await FolderDomains.giveBack(made, session)
            }
            throw error
        }
        go(asked: true)
        // A run that was turned down before leaves the earlier ones for the next.
        if isRenewed {
            Task {
                _ = await self.running?.value
                self.go(asked: false)
            }
        }
        return files.count
    }

    /// The files into the outbox, and onto the list: all, or none.
    private func put(_ files: [URL], _ session: FilexNativePlugin.Session, folder: String, key: (String, Int64?), on shelf: Shelf<UploadQueue>) throws {
        let box = try outbox()
        var rows: [UploadQueue.Row] = []
        do {
            for file in files {
                let row = UploadQueue.Row(id: UUID().uuidString, account: session.account, server: session.server, folder: folder,
                                          name: PhoneNames.clean(file.lastPathComponent, fallback: "file"), key: key.0, keyId: key.1)
                try FileManager.default.moveItem(at: file, to: box.appendingPathComponent(row.id))
                rows.append(row)
            }
            try shelf.change { $0.rows += rows }
        } catch {
            for (row, file) in zip(rows, files) { try? FileManager.default.moveItem(at: box.appendingPathComponent(row.id), to: file) }
            throw error
        }
    }

    /// A new key for the files that wait under one the server no longer accepts.
    private func renew(_ name: String, _ session: FilexNativePlugin.Session, since: Int, device: String) async throws -> Bool {
        let shelf = try self.shelf()
        guard let folder = try shelf.current().rows.first(where: { $0.key == name })?.folder else { return false }
        return try await FolderDomains.renewKey(name, "upload", verbs: "read,write", folder: folder, days: 30, device: device, session, since: since) { id in
            try shelf.change { (queue: inout UploadQueue) -> Bool in
                let mine = queue.rows.indices.filter { queue.rows[$0].key == name }
                for at in mine { queue.rows[at].keyId = id }
                return !mine.isEmpty
            }
        }
    }

    func renew(_ session: FilexNativePlugin.Session, since: Int) async {
        let names = Set(((try? shelf().current().rows) ?? []).filter { $0.account == session.account }.map(\.key))
        let device = await MainActor.run { FilexNativePlugin.deviceName }
        var isRenewed = false
        for name in names {
            do { if try await renew(name, session, since: since, device: device) { isRenewed = true } } catch {
                AppGroup.log.error("upload: no new key: \((error as NSError).domain, privacy: .public) \((error as NSError).code)")
            }
        }
        // A run that was turned down does not try those again.
        if isRenewed { _ = await running?.value }
    }

    /// The account is open: what waited for a key goes on with a new one.
    nonisolated func opened(_ session: FilexNativePlugin.Session) {
        let since = SignOuts.shared.count(session.account)
        Task {
            await self.renew(session, since: since)
            await self.go(asked: false)
        }
    }

    private let network = NWPathMonitor()
    /// What waited for the network, or for Wi-Fi, goes on when it is back.
    nonisolated func watchNetwork() {
        network.pathUpdateHandler = { path in if path.status == .satisfied { self.resume() } }
        network.start(queue: .global(qos: .utility))
    }

    /// So does what waited for the phone to be unlocked.
    nonisolated func watchLock() {
        NotificationCenter.default.addObserver(forName: UIApplication.protectedDataDidBecomeAvailableNotification, object: nil, queue: nil) { [weak self] _ in self?.resume() }
    }

    nonisolated func resume() { Task { await self.go(asked: false) } }

    private func go(asked: Bool) {
        guard running == nil, let left = try? self.shelf().read().rows, !left.isEmpty else { return }
        if asked, KeepGoing.start(
            title: AppGroup.say("upload_title", "Uploading to filex", "filex'e yükleniyor"), subtitle: left.count == 1 ? left[0].name : ServerPath.name(left[0].folder),
            work: { await self.drainOnce($0).value }, stop: { await self.pause() }) { return }
        _ = drainOnce(nil)
    }

    @discardableResult
    func drainOnce(_ progress: Progress?) -> Task<Bool, Never> {
        if let running { return running }
        let task = Task { await self.drain(progress) }
        running = task
        return task
    }

    private func pause() async {
        running?.cancel()
        _ = await running?.value
    }

    private static func tell(_ done: Int, _ total: Int, _ failed: Int, refused: Int = 0, active: Bool) {
        let state: [String: Any] = ["active": active, "done": done, "total": total, "failed": failed, "refused": refused]
        NotificationCenter.default.post(name: changed, object: nil, userInfo: state as [AnyHashable: Any])
    }

    /// Sends what is left, oldest first. What waits for the network stays in the list.
    private func drain(_ progress: Progress?) async -> Bool {
        defer { running = nil }
        let time = await MainActor.run { UIApplication.shared.beginBackgroundTask(withName: "filex uploads") }
        defer { Task { @MainActor in UIApplication.shared.endBackgroundTask(time) } }
        guard let shelf = try? self.shelf(), let box = try? outbox() else { return false }
        /// What was on the list when it could last be read. Out of reach, the rest waits for the next time.
        var known: [UploadQueue.Row] = []
        var done = 0, failed = 0, later = Set<String>(), refused = Set<String>(), signedOut = Set<String>(), listings: [String: [ServerFile]] = [:]
        while !Task.isCancelled {
            guard let rows = try? shelf.current().rows else { break }
            known = rows
            let left = rows.filter { !later.contains($0.id) }
            guard let row = left.first else { break }
            progress?.totalUnitCount = Int64(done + failed + left.count)
            progress?.completedUnitCount = Int64(done + failed)
            Self.tell(done, done + failed + left.count, failed, active: true)
            let file = box.appendingPathComponent(row.id)
            do {
                // Each row has a file until it was sent or let go: only the list could not be written then. Its key
                // is still here, as it ends with the last row. ⚠ Without the key too, the list came to a new phone
                // in a copy of the old one, and the file did not: it was never sent.
                if !FileManager.default.fileExists(atPath: file.path) {
                    if try SharedKeychain.find(row.key) == nil { failed += 1 }
                    if !drop(row, shelf, file) { later.insert(row.id) }
                    continue
                }
                guard let key = try SharedKeychain.find(row.key) else {
                    signedOut.insert(row.key)
                    later.formUnion(rows.filter { $0.key == row.key }.map(\.id))
                    continue
                }
                let client = ServerClient(server: row.server, token: String(decoding: key, as: UTF8.self), wifiOnly: KeptFolders.wifiOnly)
                var there: [ServerFile]
                if let listed = listings[row.key] { there = listed } else { there = try await client.list(row.folder) }
                _ = try await client.send(file, as: row.name, into: row.folder, there: &there, trustSize: false)
                listings[row.key] = there
                done += 1
                if !drop(row, shelf, file) { later.insert(row.id) }
            } catch ServerError.refused {
                // ⚠ The file may be the only copy there is: it and its row wait for a new key (`renew`).
                refused.insert(row.key)
                later.formUnion(rows.filter { $0.key == row.key }.map(\.id))
            } catch {
                var waits = Task.isCancelled || error is CancellationError || error as? ServerError == .unreachable
                if case .failed(let status)? = error as? ServerError, status == 429 || status >= 500 { waits = true }
                // The key or the file is behind the phone's lock.
                if (error as NSError).domain == NSOSStatusErrorDomain || (error as? CocoaError)?.code == .fileReadNoPermission { waits = true }
                if waits { later.insert(row.id) } else { failed += 1; if !drop(row, shelf, file) { later.insert(row.id) } }
            }
        }
        await endKeys(token: nil)
        let rest = try? shelf.current().rows
        // Those of a signed-out account are no part of this: the Connect screen names them.
        let here = (rest ?? known).filter { !signedOut.contains($0.key) && FileManager.default.fileExists(atPath: box.appendingPathComponent($0.id).path) }
        var left = here.count
        // Not known is not "all sent".
        if rest == nil { left = max(left, 1) }
        progress?.completedUnitCount = progress?.totalUnitCount ?? 0
        Self.tell(done, done + failed + left, failed, refused: here.filter { refused.contains($0.key) }.count, active: false)
        return failed == 0 && left == 0
    }

    /// The file goes first: a row without one is never sent again. False when the row is still on the list.
    @discardableResult
    private func drop(_ row: UploadQueue.Row, _ shelf: Shelf<UploadQueue>, _ file: URL) -> Bool {
        try? FileManager.default.removeItem(at: file)
        do {
            let last = try shelf.change { (queue: inout UploadQueue) -> UploadQueue.Row? in
                // As it is on the list: its key may have a new number.
                let now = queue.rows.first { $0.id == row.id } ?? row
                queue.rows.removeAll { $0.id == row.id }
                return queue.rows.contains { $0.key == row.key } ? nil : now
            }
            if let last { spent.append(last) }
            return true
        } catch { return false }
    }

    /// Rows whose key no file needs any more.
    private var spent: [UploadQueue.Row] = []

    @discardableResult
    private func endKeys(token: String?) async -> [ServerClient.Revocation] {
        let rows = spent
        spent = []
        var outcomes: [ServerClient.Revocation] = []
        for row in rows {
            outcomes.append(await FolderDomains.revoke(server: row.server, key: row.key, keyId: row.keyId, accountToken: token))
        }
        return outcomes
    }

    /// How many uploads `forget` would cancel; nil when the list cannot be read.
    func waiting(_ account: String?) -> Int? {
        guard let box = try? outbox(), let rows = try? shelf().written().rows else { return nil }
        // One without its file was sent, and only waits to be taken off the list.
        return rows.filter { $0.account == account && FileManager.default.fileExists(atPath: box.appendingPathComponent($0.id).path) }.count
    }

    /// The accounts files wait for.
    func accounts() -> [String] { Array(Set(((try? shelf().written().rows) ?? []).map(\.account))) }

    /// A sign-out: the files stay, and wait without a key for the same account.
    func leave(_ account: String, token: String?) async -> [ServerClient.Revocation] {
        guard let shelf = try? self.shelf(), let rows = try? shelf.current().rows else { return [.failed] }
        guard rows.contains(where: { $0.account == account }) else { return [] }
        await pause()
        var outcomes: [ServerClient.Revocation] = [], ended = Set<String>()
        for row in (try? shelf.current().rows) ?? rows where row.account == account && ended.insert(row.key).inserted {
            outcomes.append(await FolderDomains.revoke(server: row.server, key: row.key, keyId: row.keyId, accountToken: token))
        }
        Self.tell(0, 0, 0, active: false)
        go(asked: false)
        return outcomes
    }

    /// Its account was signed out: its key went, and it waits for the same one. ⚠ A Keychain that is out of reach says nothing.
    private static func isLeft(_ row: UploadQueue.Row) -> Bool {
        do { return try SharedKeychain.find(row.key) == nil } catch { return false }
    }

    /// ⚠ Not what another account left here when it was signed out: that has no key.
    func cancel() async {
        let rows = (try? shelf().current().rows) ?? []
        for account in Set(rows.map(\.account)) {
            let mine = rows.filter { $0.account == account }
            if mine.contains(where: { !Self.isLeft($0) }) { await forget(account, token: nil) }
        }
    }

    /// The account goes, or the person's Cancel: what has not gone up is forgotten.
    @discardableResult
    func forget(_ account: String?, token: String?) async -> [ServerClient.Revocation] {
        guard let shelf = try? self.shelf(), let box = try? outbox(), let rows = try? shelf.current().rows else { return [.failed] }
        guard rows.contains(where: { account == nil || $0.account == account }) else { return [] }
        await pause()
        var isLeft = false
        do {
            for row in try shelf.current().rows where account == nil || row.account == account {
                if !drop(row, shelf, box.appendingPathComponent(row.id)) { isLeft = true }
            }
        } catch { isLeft = true }
        let outcomes = await endKeys(token: token) + (isLeft ? [.failed] : [])
        Self.tell(0, 0, 0, active: false)
        go(asked: false)
        return outcomes
    }
}

extension ServerClient {
    /// The folder as the file view names it: `Files://Docs`; with several
    /// storages also `Files/Docs`; with one, `Docs` alone. Refuses a place
    /// that holds no files of its own (the list of storages, the trash).
    func place(_ shown: String) async throws -> String {
        let raw = shown.trimmingCharacters(in: .whitespaces)
        let path = raw.contains("://") ? raw : Self.place(raw, storages: try await storages())
        let virtual: Set<String> = [".trash", ".recent", ".starred", ".shared", ".home"]
        guard let path, let clean = ServerPath.clean(path), !clean.split(separator: "/").contains(where: { virtual.contains(String($0)) }) else {
            throw ServerError.because("place")
        }
        return clean
    }

    static func place(_ raw: String, storages: [String]) -> String? {
        let clean = raw.trimmingCharacters(in: CharacterSet(charactersIn: "/"))
        if storages.count == 1 { return storages[0] + "://" + clean }
        let parts = clean.split(separator: "/", maxSplits: 1).map(String.init)
        guard let storage = parts.first, storages.contains(storage) else { return nil }
        return storage + "://" + (parts.count > 1 ? parts[1] : "")
    }
}

/// Where files to upload come from: the photos, the camera or the Files app, the
/// same three the file view's own Upload offers in a browser. The photos are
/// iOS's own picker: the app gets what is picked and needs no permission.
@MainActor
final class UploadPicker: NSObject, UIDocumentPickerDelegate, PHPickerViewControllerDelegate, UIImagePickerControllerDelegate,
    UINavigationControllerDelegate, UIAdaptivePresentationControllerDelegate {
    typealias Picked = (files: [URL], skipped: Int)
    static let shared = UploadPicker()
    private var answer: ((Picked) -> Void)?

    func pick(over host: UIViewController?) async -> Picked {
        guard let host, host.presentedViewController == nil, answer == nil else { return ([], 0) }
        return await withCheckedContinuation { continuation in
            answer = { continuation.resume(returning: $0) }
            let sheet = UIAlertController(title: nil, message: nil, preferredStyle: .actionSheet)
            sheet.addAction(UIAlertAction(title: AppGroup.say("upload_photos", "Photo Library", "Fotoğraf Arşivi"), style: .default) { _ in self.photos(host) })
            // Refused once, it would be a black screen.
            if UIImagePickerController.isSourceTypeAvailable(.camera), ![.denied, .restricted].contains(AVCaptureDevice.authorizationStatus(for: .video)) {
                sheet.addAction(UIAlertAction(title: AppGroup.say("upload_camera", "Take Photo or Video", "Fotoğraf veya Video Çek"), style: .default) { _ in self.camera(host) })
            }
            sheet.addAction(UIAlertAction(title: AppGroup.say("upload_files", "Choose Files", "Dosya Seç"), style: .default) { _ in self.files(host) })
            sheet.addAction(UIAlertAction(title: AppGroup.say("cancel", "Cancel", "Vazgeç"), style: .cancel) { _ in self.finish([]) })
            sheet.popoverPresentationController?.sourceView = host.view
            sheet.popoverPresentationController?.sourceRect = CGRect(x: host.view.bounds.midX, y: host.view.bounds.midY, width: 1, height: 1)
            sheet.popoverPresentationController?.permittedArrowDirections = []
            host.present(sheet, animated: true)
        }
    }

    private func finish(_ files: [URL], skipped: Int = 0) {
        let done = answer
        answer = nil
        done?((files, skipped))
    }

    private func show(_ picker: UIViewController, over host: UIViewController) {
        // Pulled down, not every picker says that nothing was picked.
        picker.presentationController?.delegate = self
        host.present(picker, animated: true)
    }

    func presentationControllerDidDismiss(_ presentationController: UIPresentationController) { finish([]) }

    // --- the Files app

    private func files(_ host: UIViewController) {
        let picker = UIDocumentPickerViewController(forOpeningContentTypes: [.item], asCopy: true)
        picker.allowsMultipleSelection = true
        picker.delegate = self
        show(picker, over: host)
    }
    func documentPicker(_ controller: UIDocumentPickerViewController, didPickDocumentsAt urls: [URL]) { finish(urls) }
    func documentPickerWasCancelled(_ controller: UIDocumentPickerViewController) { finish([]) }

    // --- the photos

    private func photos(_ host: UIViewController) {
        var wanted = PHPickerConfiguration()
        wanted.selectionLimit = 0
        // As it was taken, not made into another format.
        wanted.preferredAssetRepresentationMode = .current
        let picker = PHPickerViewController(configuration: wanted)
        picker.delegate = self
        show(picker, over: host)
    }

    func picker(_ picker: PHPickerViewController, didFinishPicking results: [PHPickerResult]) {
        picker.dismiss(animated: true)
        let items = results.map(\.itemProvider)
        Task {
            var files: [URL] = []
            // One after another: a photo that is only in iCloud is fetched first.
            for item in items { if let file = await Self.copy(item) { files.append(file) } }
            finish(files, skipped: items.count - files.count)
        }
    }

    /// The photo's or video's own file, in a place of its own: iOS takes back the one it hands over.
    nonisolated static func copy(_ item: NSItemProvider) async -> URL? {
        let types = item.registeredTypeIdentifiers
        guard let type = types.first(where: { UTType($0).map { $0.conforms(to: .image) || $0.conforms(to: .movie) } ?? false }) ?? types.first else { return nil }
        return await withCheckedContinuation { continuation in
            _ = item.loadFileRepresentation(forTypeIdentifier: type) { file, error in
                if let error { AppGroup.log.error("upload: not read: \((error as NSError).domain, privacy: .public) \((error as NSError).code)") }
                continuation.resume(returning: file.flatMap { from in try? place(from.lastPathComponent) { try FileManager.default.copyItem(at: from, to: $0) } })
            }
        }
    }

    nonisolated private static func place(_ name: String, _ write: (URL) throws -> Void) throws -> URL {
        let folder = FileManager.default.temporaryDirectory.appendingPathComponent("picked-" + UUID().uuidString, isDirectory: true)
        try FileManager.default.createDirectory(at: folder, withIntermediateDirectories: true)
        let file = folder.appendingPathComponent(name)
        try write(file)
        return file
    }

    /// The place of its own a picked photo had: empty once it was taken over.
    nonisolated static func clear(_ file: URL) {
        let folder = file.deletingLastPathComponent()
        if folder.lastPathComponent.hasPrefix("picked-") { try? FileManager.default.removeItem(at: folder) }
    }

    // --- the camera

    private func camera(_ host: UIViewController) {
        let picker = UIImagePickerController()
        picker.sourceType = .camera
        let can = UIImagePickerController.availableMediaTypes(for: .camera) ?? []
        picker.mediaTypes = [UTType.image.identifier, UTType.movie.identifier].filter(can.contains)
        picker.videoQuality = .typeHigh
        picker.delegate = self
        show(picker, over: host)
    }

    func imagePickerControllerDidCancel(_ picker: UIImagePickerController) {
        picker.dismiss(animated: true)
        finish([])
    }

    func imagePickerController(_ picker: UIImagePickerController, didFinishPickingMediaWithInfo info: [UIImagePickerController.InfoKey: Any]) {
        picker.dismiss(animated: true)
        let form = DateFormatter()
        form.locale = Locale(identifier: "en_US_POSIX")
        form.dateFormat = "yyyyMMdd_HHmmss"
        let name = form.string(from: Date())
        let video = info[.mediaURL] as? URL
        let photo = info[.originalImage] as? UIImage
        Task.detached {
            let file: URL?
            if let video {
                file = try? Self.place("VID_\(name).\(video.pathExtension.lowercased())") { try FileManager.default.copyItem(at: video, to: $0) }
            } else {
                file = photo?.jpegData(compressionQuality: 0.92).flatMap { data in try? Self.place("IMG_\(name).jpg") { try data.write(to: $0) } }
            }
            await self.finish(file.map { [$0] } ?? [], skipped: file == nil ? 1 : 0)
        }
    }
}

extension FilexNativePlugin {
    func watchUploads() {
        UploadRunner.shared.watchNetwork()
        UploadRunner.shared.watchLock()
        NotificationCenter.default.addObserver(forName: UploadRunner.changed, object: nil, queue: nil) { [weak self] note in
            guard let state = note.userInfo as? [String: Any] else { return }
            self?.notifyListeners("uploadState", data: state)
        }
    }

    @objc func uploadInBackground(_ call: CAPPluginCall) {
        answer(call) { [self] in
            let session = try session(call, "accountId")
            let files = SharedFiles.shared.urls(call.getArray("files", String.self) ?? [])
            let device = await MainActor.run { Self.deviceName }
            return ["started": try await UploadRunner.shared.take(files, session, to: call.getString("path") ?? "", device: device)]
        }
    }

    @objc func pickUploads(_ call: CAPPluginCall) {
        answer(call) { [self] in
            let session = try session(call, "accountId")
            let device = await MainActor.run { Self.deviceName }
            // Asked first: nobody picks files for a folder that takes none.
            _ = try await UploadRunner.shared.take([], session, to: call.getString("path") ?? "", device: device)
            let picked = await UploadPicker.shared.pick(over: bridge?.viewController)
            defer { for file in picked.files { UploadPicker.clear(file) } }
            let started = picked.files.isEmpty ? 0 : try await UploadRunner.shared.take(picked.files, session, to: call.getString("path") ?? "", device: device)
            return ["started": started, "skipped": picked.skipped]
        }
    }

    @objc func cancelUploads(_ call: CAPPluginCall) {
        answer(call) { await UploadRunner.shared.cancel(); return [:] }
    }
}
