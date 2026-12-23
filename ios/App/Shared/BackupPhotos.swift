import Foundation
import Photos

/// The camera roll as the backup sees it, for the app and the PhotoKit extension.
enum BackupPhotos {
    struct Part {
        /// "original", "edited" or "motion".
        let kind: String
        let resource: PHAssetResource
        let name: String
    }

    /// "all", "some" (the person chose photos) or "none".
    static var access: String {
        switch PHPhotoLibrary.authorizationStatus(for: .readWrite) {
        case .authorized: return "all"
        case .limited: return "some"
        default: return "none"
        }
    }

    static func assets(includeVideos: Bool) -> PHFetchResult<PHAsset> {
        let options = PHFetchOptions()
        let types = includeVideos ? [PHAssetMediaType.image.rawValue, PHAssetMediaType.video.rawValue] : [PHAssetMediaType.image.rawValue]
        options.predicate = NSPredicate(format: "mediaType IN %@", types)
        // The newest first: what was just taken is what a lost phone would lose.
        options.sortDescriptors = [NSSortDescriptor(key: "creationDate", ascending: false)]
        options.includeAssetSourceTypes = [.typeUserLibrary]
        return PHAsset.fetchAssets(with: options)
    }

    static func modified(_ asset: PHAsset) -> Int64 {
        Int64((asset.modificationDate ?? asset.creationDate ?? .distantPast).timeIntervalSince1970)
    }

    static func missing(_ entry: BackupAccount, _ ledger: BackupLedger, limit: Int = .max) throws -> [PHAsset] {
        let finished = try ledger.finished(entry.account)
        var missing: [PHAsset] = []
        assets(includeVideos: entry.includeVideos).enumerateObjects { asset, _, stop in
            if !finished.contains(BackupLedger.key(asset.localIdentifier, modified(asset))) { missing.append(asset) }
            if missing.count >= limit { stop.pointee = true }
        }
        return missing
    }

    /// The original, the edited version beside it (named IMG_E1234, as the
    /// phone names it), and a Live Photo's film when videos are wanted.
    static func parts(of asset: PHAsset, includeVideos: Bool) -> [Part] {
        let resources = PHAssetResource.assetResources(for: asset)
        let video = asset.mediaType == .video
        var parts: [Part] = []
        func add(_ kind: String, _ type: PHAssetResourceType, _ rename: (String) -> String = { $0 }) {
            guard let resource = resources.first(where: { $0.type == type }) else { return }
            let name = PhoneNames.clean(resource.originalFilename, fallback: video ? "video.mov" : "photo.jpg")
            parts.append(Part(kind: kind, resource: resource, name: rename(name)))
        }
        add("original", video ? .video : .photo)
        let own = parts.first?.name
        add("edited", video ? .fullSizeVideo : .fullSizePhoto) { edited in
            guard let own else { return edited }
            let ext = (edited as NSString).pathExtension
            let stem = (own as NSString).deletingPathExtension
            let marked = stem.hasPrefix("IMG_") ? "IMG_E" + stem.dropFirst(4) : stem + " (edited)"
            return ext.isEmpty ? marked : marked + "." + ext
        }
        if includeVideos, !video { add("motion", .pairedVideo) }
        return parts
    }

    /// Marks the asset whole when each of its parts is done.
    static func close(_ asset: PHAsset, _ entry: BackupAccount, _ ledger: BackupLedger) throws {
        let done = Set(try ledger.parts(entry.account, asset: asset.localIdentifier, modified: modified(asset))
            .filter { $0.state == .done }.map(\.part))
        guard parts(of: asset, includeVideos: entry.includeVideos).allSatisfy({ done.contains($0.kind) }) else { return }
        try ledger.set(entry.account, asset: asset.localIdentifier, part: BackupLedger.whole, modified: modified(asset), remote: "", state: .done)
    }
}
