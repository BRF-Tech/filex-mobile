import FileProvider
import Foundation
import UIKit

/// Fetches every file of the kept folders, so that they open without a
/// connection. iOS has no "keep downloaded" for a provider (macOS does): the
/// app reads each file through the Files app's own coordination, which has the
/// extension download it. iOS may still remove copies when the phone runs out
/// of room, and drops one that changed on the server; the next pass brings it back.
actor FolderFiller {
    static let shared = FolderFiller()
    private var running: [Int: Task<Bool, Never>] = [:]

    func isFilling(_ pinId: Int) -> Bool { running[pinId] != nil }

    nonisolated func fillAll() async {
        guard let folders = try? KeptFolders.shelf().read().folders else { return }
        for folder in folders { _ = await fill(folder, nil).value }
    }

    @discardableResult
    func fill(_ folder: KeptFolder, _ progress: Progress?) -> Task<Bool, Never> {
        if let task = running[folder.pinId] { return task }
        let task = Task { await self.pass(folder, progress) }
        running[folder.pinId] = task
        return task
    }

    func stop(_ pinId: Int) async {
        running[pinId]?.cancel()
        _ = await running[pinId]?.value
    }

    private func pass(_ folder: KeptFolder, _ progress: Progress?) async -> Bool {
        defer { running[folder.pinId] = nil }
        let time = await MainActor.run { UIApplication.shared.beginBackgroundTask(withName: "filex folder") }
        defer { Task { @MainActor in UIApplication.shared.endBackgroundTask(time) } }
        let root: URL
        do {
            guard let manager = FolderDomains.manager(folder) else { return false }
            root = try await manager.getUserVisibleURL(for: .rootContainer)
        } catch { AppGroup.log.error("folder: no place in the Files app: \((error as NSError).domain, privacy: .public) \((error as NSError).code)"); return false }
        let scoped = root.startAccessingSecurityScopedResource()
        defer { if scoped { root.stopAccessingSecurityScopedResource() } }
        var folders = [root], complete = true
        while let next = folders.popLast(), !Task.isCancelled {
            guard let entries = await Self.read(next, { try FileManager.default.contentsOfDirectory(at: $0, includingPropertiesForKeys: [.isDirectoryKey]) }) else {
                complete = false
                continue
            }
            var files: [URL] = []
            for entry in entries where entry.lastPathComponent != ".Trash" { // The system's own.
                if (try? entry.resourceValues(forKeys: [.isDirectoryKey]))?.isDirectory == true { folders.append(entry) } else { files.append(entry) }
            }
            progress?.totalUnitCount += Int64(files.count)
            for file in files where !Task.isCancelled {
                if !Self.isHere(file), await Self.read(file, { _ in true }) == nil { complete = false }
                progress?.completedUnitCount += 1
            }
        }
        return complete && !Task.isCancelled
    }

    /// The files of a place that are only on this phone. Not complete: there may be more than could be looked at.
    static func unsent(_ domain: NSFileProviderDomain, within seconds: UInt64 = 15) async -> Seen {
        let work = Task { () -> Seen in
            guard let root = try? await NSFileProviderManager(for: domain)?.getUserVisibleURL(for: .rootContainer) else { return Seen(isComplete: false) }
            let scoped = root.startAccessingSecurityScopedResource()
            defer { if scoped { root.stopAccessingSecurityScopedResource() } }
            return await settled { await look(root) }
        }
        let limit = Task { try await Task.sleep(nanoseconds: seconds * 1_000_000_000); work.cancel() }
        defer { limit.cancel() }
        return await work.value
    }

    /// What a look at a place found. `isComplete`: every folder listed here was read, every file in them
    /// said whether it is sent, and the time was enough. `isFresh`: something in it changed moments ago.
    struct Seen: Equatable { var count = 0, isComplete = true, isFresh = false }

    /// ⚠ iOS calls a file that was just written "uploaded" until it has taken note of it: where
    /// something changed moments ago, none is only an answer once it still is a little later.
    static func settled(within seconds: TimeInterval = freshFor, every pause: TimeInterval = 0.3, _ look: () async -> Seen) async -> Seen {
        let end = Date().addingTimeInterval(seconds)
        var isFirst = true
        while true {
            var seen = await look()
            guard seen.count == 0, seen.isComplete, seen.isFresh else { return seen }
            seen.isComplete = false // Unless a later look finds it at rest.
            guard isFirst || Date() < end else { return seen }
            isFirst = false
            do { try await Task.sleep(nanoseconds: UInt64(pause * 1_000_000_000)) } catch { return seen }
        }
    }

    static let freshFor: TimeInterval = 5

    /// Whether the file was written, put here or renamed moments ago. Its own date does not say: a copy keeps the old one.
    static func isFresh(_ file: URL, now: Date = Date()) -> Bool {
        var found = stat()
        guard lstat(file.path, &found) == 0 else { return false }
        let age = now.timeIntervalSince1970 - Double(found.st_ctimespec.tv_sec) - Double(found.st_ctimespec.tv_nsec) / 1_000_000_000
        return abs(age) < freshFor
    }

    /// ⚠ Folders iOS has not listed here yet are left out: nothing in them is only here, and looking into them would list a whole server.
    static func look(_ root: URL) async -> Seen {
        var folders = [root], seen = Seen()
        while let next = folders.popLast() {
            guard !Task.isCancelled, let entries = await read(next, { try FileManager.default.contentsOfDirectory(at: $0, includingPropertiesForKeys: [.isDirectoryKey]) }) else {
                seen.isComplete = false
                continue
            }
            for var entry in entries where entry.lastPathComponent != ".Trash" {
                entry.removeAllCachedResourceValues()
                if isFresh(entry) { seen.isFresh = true }
                let state = try? entry.resourceValues(forKeys: [.isDirectoryKey, .ubiquitousItemIsUploadedKey])
                if state?.isDirectory == true {
                    if isListed(entry) { folders.append(entry) }
                } else if let sent = state?.ubiquitousItemIsUploaded {
                    if !sent { seen.count += 1 }
                } else { seen.isComplete = false }
            }
        }
        if Task.isCancelled { seen.isComplete = false }
        return seen
    }

    /// False for a folder of which only the name is here. ⚠ Not its download status: that one may
    /// also say "not downloaded" of a folder whose files are not all here.
    static func isListed(_ folder: URL) -> Bool {
        var found = stat()
        guard lstat(folder.path, &found) == 0 else { return true }
        return found.st_flags & 0x4000_0000 == 0 // SF_DATALESS
    }

    /// Whether iOS says that the server has the file; nil when it does not say.
    static func isSent(_ file: URL) -> Bool? {
        let scoped = file.startAccessingSecurityScopedResource()
        defer { if scoped { file.stopAccessingSecurityScopedResource() } }
        var file = file
        file.removeAllCachedResourceValues()
        return (try? file.resourceValues(forKeys: [.ubiquitousItemIsUploadedKey]))?.ubiquitousItemIsUploaded
    }

    static func isHere(_ file: URL) -> Bool {
        var file = file
        file.removeAllCachedResourceValues()
        let state = (try? file.resourceValues(forKeys: [.ubiquitousItemDownloadingStatusKey]))?.ubiquitousItemDownloadingStatus
        return state == .current
    }

    /// Reads with coordination, off the shared threads: it blocks until the copy is here.
    private static func read<T>(_ url: URL, _ work: @escaping (URL) throws -> T) async -> T? {
        try? await fetch(url, work).get()
    }

    /// Whether iOS turns down the folder's first page without asking its
    /// extension: that is how a place the person has not turned on answers.
    static func isRefused(_ manager: NSFileProviderManager?) async -> Bool {
        do {
            guard let manager else { return false }
            let root = try await manager.getUserVisibleURL(for: .rootContainer)
            let scoped = root.startAccessingSecurityScopedResource()
            defer { if scoped { root.stopAccessingSecurityScopedResource() } }
            // One that is on may take its time; that is no refusal.
            let look = Task { try await fetch(root) { _ in }.get() }
            let limit = Task { try await Task.sleep(nanoseconds: 6_000_000_000); look.cancel() }
            defer { limit.cancel() }
            try await look.value
            return false
        } catch let error as NSError {
            return error.domain == NSFileProviderErrorDomain && error.code == -2011 // .domainDisabled
                || error.domain == NSCocoaErrorDomain && error.code == NSXPCConnectionInvalid
        }
    }

    private static func fetch<T>(_ url: URL, _ work: @escaping (URL) throws -> T) async -> Result<T, Error> {
        nonisolated(unsafe) let coordinator = NSFileCoordinator()
        return await withTaskCancellationHandler {
            await withCheckedContinuation { answer in
                DispatchQueue.global(qos: .utility).async {
                    var result: Result<T, Error> = .failure(CocoaError(.fileReadUnknown))
                    var failure: NSError?
                    coordinator.coordinate(readingItemAt: url, options: [], error: &failure) { place in result = Result { try work(place) } }
                    if let failure { result = .failure(failure); AppGroup.log.error("folder: not read: \(failure.domain, privacy: .public) \(failure.code)") }
                    answer.resume(returning: result)
                }
            }
        } onCancel: { coordinator.cancel() }
    }
}
