import Foundation

/// The request iOS sends a photo with: filex's door for resumable uploads
/// (docs/PLAN.md §3, shared code point 5). The system adds the draft's own headers.
enum UploadRequest {
    static let path = "/api/files/upload/resumable"

    static func make(_ entry: BackupAccount, name: String) -> URLRequest? {
        guard let key = SharedKeychain.load(entry.keyName) else { return nil }
        let client = ServerClient(server: entry.server, token: String(decoding: key, as: UTF8.self))
        // No digest: iOS reads the photo itself and does not give the bytes beforehand.
        guard var request = try? client.request("POST", path, [("path", entry.folder), ("name", name), ("expect", "none")]) else { return nil }
        request.setValue("application/octet-stream", forHTTPHeaderField: "Content-Type")
        ServerClient.hold(&request, wifiOnly: entry.wifiOnly || KeptFolders.wifiOnly)
        return request
    }

    /// Which server, folder and name a finished job was for.
    static func place(_ url: URL?) -> (server: String, folder: String, name: String)? {
        guard let url, let parts = URLComponents(url: url, resolvingAgainstBaseURL: false),
              let end = url.absoluteString.range(of: path + "?"),
              let folder = parts.queryItems?.first(where: { $0.name == "path" })?.value,
              let name = parts.queryItems?.first(where: { $0.name == "name" })?.value else { return nil }
        return (String(url.absoluteString[..<end.lowerBound]), folder, name)
    }
}
