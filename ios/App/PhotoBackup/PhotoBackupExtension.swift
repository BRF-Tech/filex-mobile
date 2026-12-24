import ExtensionFoundation
import Foundation
import Photos
import UIKit

/// iOS asks for photos to send and sends them itself, with the app closed
/// (iOS 26.1). Each goes straight to the person's own server with the backup
/// folder's key.
final class PhotoUploads {
    private let stopLock = NSLock()
    private var ended = false
    private var stopped: Bool { stopLock.lock(); defer { stopLock.unlock() }; return ended }
    func stop() { stopLock.lock(); ended = true; stopLock.unlock() }

    @available(iOS 26.1, *)
    func run() async -> PHBackgroundResourceUploadProcessingResult {
        do {
            let book = try BackupBook.shelf()
            let ledger = try BackupLedger()
            // Out of reach: iOS asks again. As no accounts, its finished jobs would be let go unnoted.
            let accounts = try book.current().accounts.filter { $0.enabled && $0.resumable }
            try await settle(accounts, ledger)
            var more = false
            for entry in accounts where !stopped {
                if entry.chargingOnly, await !charging() { continue }
                more = try await fill(entry, ledger) || more
                try? book.change { $0.edit(entry.account) { $0.lastRun = Int64(Date().timeIntervalSince1970 * 1000) } }
            }
            return more ? .processing : .completed
        } catch {
            // "Failure" makes iOS wait longer each time; a full queue is not one.
            if (error as NSError).domain == PHPhotosErrorDomain, (error as NSError).code == PHPhotosError.limitExceeded.rawValue { return .processing }
            return .failure
        }
    }

    @MainActor private func charging() -> Bool {
        UIDevice.current.isBatteryMonitoringEnabled = true
        return UIDevice.current.batteryState != .unplugged
    }

    /// The jobs iOS has finished: noted, tried once more, and let go to make room.
    /// Not once more where the name is in the folder by now: the photo may have
    /// arrived with only the answer lost. The app compares the two, and sends in
    /// parts what does not pass in one request (a proxy's limit).
    @available(iOS 26.1, *)
    private func settle(_ accounts: [BackupAccount], _ ledger: BackupLedger) async throws {
        let library = PHPhotoLibrary.shared()
        var names: [String: Set<String>] = [:]
        for action in [PHAssetResourceUploadJob.Action.retry, .acknowledge] {
            let jobs = PHAssetResourceUploadJob.fetchJobs(action: action, options: nil)
            for n in 0..<jobs.count where !stopped {
                let job = jobs.object(at: n)
                let place = UploadRequest.place(job.destination.url)
                let entry = accounts.first { $0.server == place?.server && $0.folder == place?.folder }
                var again: URLRequest?
                if action == .retry, let entry, let place {
                    if names[entry.account] == nil, let there = try? await folder(entry)?.list(entry.folder) {
                        names[entry.account] = Set(there.map { $0.name.lowercased() })
                    }
                    if names[entry.account]?.contains(place.name.lowercased()) == false { again = UploadRequest.make(entry, name: place.name) }
                }
                if action == .retry, again == nil { continue }
                try library.performChangesAndWait { [again] in
                    let change = PHAssetResourceUploadJobChangeRequest(for: job)
                    if let again { change?.retry(destination: again) } else { change?.acknowledge() }
                }
                guard again == nil, let entry, let place, let row = try ledger.row(entry.account, remote: ServerPath.join(place.folder, place.name)),
                      row.state == .queued else { continue }
                try ledger.set(entry.account, asset: row.asset, part: row.part, modified: row.modified,
                               remote: ServerPath.join(place.folder, place.name), state: job.state == .succeeded ? .done : .failed)
                if job.state == .succeeded, let asset = PHAsset.fetchAssets(withLocalIdentifiers: [row.asset], options: nil).firstObject {
                    try BackupPhotos.close(asset, entry, ledger)
                }
            }
        }
    }

    private func folder(_ entry: BackupAccount) -> ServerClient? {
        SharedKeychain.load(entry.keyName).map {
            ServerClient(server: entry.server, token: String(decoding: $0, as: UTF8.self), wifiOnly: entry.wifiOnly || KeptFolders.wifiOnly)
        }
    }

    /// New jobs while there is room. True when photos are left for the next time.
    @available(iOS 26.1, *)
    private func fill(_ entry: BackupAccount, _ ledger: BackupLedger) async throws -> Bool {
        guard let there = try? await folder(entry)?.list(entry.folder) else { return false }
        var taken = Set(there.map { $0.name.lowercased() })
        let missing = try BackupPhotos.missing(entry, ledger, limit: PHAssetResourceUploadJob.jobLimit * 2)
        let library = PHPhotoLibrary.shared()
        for asset in missing {
            if stopped { return true }
            let modified = BackupPhotos.modified(asset)
            let known = try ledger.parts(entry.account, asset: asset.localIdentifier, modified: modified)
            for part in BackupPhotos.parts(of: asset, includeVideos: entry.includeVideos) {
                // Sent, on its way, or refused before: the app looks at those, as it can compare the bytes.
                if known.contains(where: { $0.part == part.kind }) { continue }
                // A name the folder has may be this photo or another; the app decides.
                guard !taken.contains(part.name.lowercased()), let request = UploadRequest.make(entry, name: part.name) else { continue }
                try library.performChangesAndWait {
                    if #available(iOS 26.4, *) {
                        _ = PHAssetResourceUploadJobChangeRequest.creationRequestForJob(destination: request, resource: part.resource)
                    } else {
                        PHAssetResourceUploadJobChangeRequest.createJob(destination: request, resource: part.resource)
                    }
                }
                taken.insert(part.name.lowercased())
                try ledger.set(entry.account, asset: asset.localIdentifier, part: part.kind, modified: modified,
                               remote: ServerPath.join(entry.folder, part.name), state: .queued)
            }
        }
        return false
    }
}

#if compiler(>=6.4)
@main
struct PhotoBackupEntry {
    static func main() throws {
        if #available(iOS 27.0, *) { try PhotoBackupJobs.main() } else { try PhotoBackup.main() }
    }
}

@available(iOS 27.0, *)
final class PhotoBackupJobs: PHBackgroundResourceUploadJobExtension {
    private let uploads = PhotoUploads()
    required init() {}
    func processJobs() async -> PHBackgroundResourceUploadProcessingResult { await uploads.run() }
    func willTerminate() async { uploads.stop() }
}
#else
@main
struct PhotoBackupEntry {
    static func main() throws { try PhotoBackup.main() }
}
#endif

@available(iOS 26.1, *)
final class PhotoBackup: PHBackgroundResourceUploadExtension {
    private let uploads = PhotoUploads()
    required init() {}

    func process() -> PHBackgroundResourceUploadProcessingResult {
        let done = DispatchSemaphore(value: 0)
        let box = Box()
        Task {
            box.result = await uploads.run()
            done.signal()
        }
        done.wait()
        return box.result
    }
    func notifyTermination() { uploads.stop() }

    private final class Box: @unchecked Sendable { var result = PHBackgroundResourceUploadProcessingResult.failure }
}
