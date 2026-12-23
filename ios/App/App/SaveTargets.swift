import Capacitor
import UIKit

/// The page's save dialog. iOS has no dialog that names a file before it
/// exists: the page writes a temporary copy, then the system asks where it goes.
final class SaveTargets: NSObject, UIDocumentPickerDelegate {
    private struct Target { let file: URL; let handle: FileHandle }
    private let queue = DispatchQueue(label: "sh.brf.filex.saves", qos: .userInitiated)
    private var targets: [String: Target] = [:]
    private var asking: ((Bool) -> Void)?

    private static func place(_ name: String) throws -> URL {
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent("save-" + UUID().uuidString, isDirectory: true)
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true,
                                                attributes: [.protectionKey: FileProtectionType.complete])
        return dir.appendingPathComponent(name)
    }

    static func remove(_ file: URL) { try? FileManager.default.removeItem(at: file.deletingLastPathComponent()) }

    func pick(_ call: CAPPluginCall) {
        guard let name = call.getString("name"), ServerPath.validName(name) else { call.reject("invalid name"); return }
        queue.async { [self] in
            do {
                let file = try Self.place(name)
                guard FileManager.default.createFile(atPath: file.path, contents: nil) else { throw CocoaError(.fileWriteUnknown) }
                let id = UUID().uuidString
                targets[id] = Target(file: file, handle: try FileHandle(forWritingTo: file))
                call.resolve(["targetId": id])
            } catch { call.reject("save failed") }
        }
    }

    func write(_ call: CAPPluginCall) {
        queue.async { [self] in
            guard let target = targets[call.getString("targetId") ?? ""] else { call.reject("unknown target"); return }
            guard let data = Data(base64Encoded: call.getString("data") ?? ""), (try? target.handle.write(contentsOf: data)) != nil else {
                call.reject("save failed"); return
            }
            call.resolve()
        }
    }

    func close(_ call: CAPPluginCall, over host: UIViewController?) {
        queue.async { [self] in
            guard let target = targets.removeValue(forKey: call.getString("targetId") ?? "") else { call.reject("unknown target"); return }
            guard (try? target.handle.close()) != nil else { Self.remove(target.file); call.reject("save failed"); return }
            export(target.file, over: host) { saved in
                Self.remove(target.file)
                // Turned away is the person's answer, not a failure.
                if saved == nil { call.reject("save failed") } else { call.resolve() }
            }
        }
    }

    func abort(_ call: CAPPluginCall) {
        queue.async { [self] in
            if let target = targets.removeValue(forKey: call.getString("targetId") ?? "") {
                try? target.handle.close()
                Self.remove(target.file)
            }
            call.resolve()
        }
    }

    /// Fetches a server file with the account's key, then asks where it goes.
    func fromServer(_ call: CAPPluginCall, _ session: FilexNativePlugin.Session, over host: UIViewController?) {
        guard let path = call.getString("path"), !path.isEmpty, let name = call.getString("name"), ServerPath.validName(name) else {
            call.reject("invalid name"); return
        }
        Task {
            do {
                let file = try Self.place(name)
                do {
                    try await ServerClient(server: session.server, token: session.token).download(path, to: file)
                } catch { Self.remove(file); throw error }
                let bytes = (try? FileManager.default.attributesOfItem(atPath: file.path)[.size] as? NSNumber)?.int64Value ?? 0
                export(file, over: host) { saved in
                    Self.remove(file)
                    if saved == nil { call.reject("save failed") } else { call.resolve(["saved": saved == true, "bytes": bytes]) }
                }
            } catch { call.reject("save failed", (error as? ServerError)?.code ?? "failed") }
        }
    }

    /// True when saved, false when turned away, nil when the dialog could not open.
    private func export(_ file: URL, over host: UIViewController?, _ done: @escaping (Bool?) -> Void) {
        DispatchQueue.main.async { [self] in
            guard let host, host.view.window != nil, host.presentedViewController == nil, asking == nil else { done(nil); return }
            let picker = UIDocumentPickerViewController(forExporting: [file], asCopy: true)
            picker.shouldShowFileExtensions = true
            picker.delegate = self
            asking = { done($0) }
            host.present(picker, animated: true)
        }
    }

    private func answer(_ saved: Bool) {
        let done = asking
        asking = nil
        done?(saved)
    }
    func documentPicker(_ controller: UIDocumentPickerViewController, didPickDocumentsAt urls: [URL]) { answer(!urls.isEmpty) }
    func documentPickerWasCancelled(_ controller: UIDocumentPickerViewController) { answer(false) }
}

extension FilexNativePlugin {
    @objc func pickSaveTarget(_ call: CAPPluginCall) { saves.pick(call) }
    @objc func targetWrite(_ call: CAPPluginCall) { saves.write(call) }
    @objc func targetClose(_ call: CAPPluginCall) { saves.close(call, over: bridge?.viewController) }
    @objc func targetAbort(_ call: CAPPluginCall) { saves.abort(call) }
    @objc func saveFromServer(_ call: CAPPluginCall) {
        guard let session, session.account == call.getString("account"), session.server == call.getString("serverUrl") else {
            call.reject("locked"); return
        }
        saves.fromServer(call, session, over: bridge?.viewController)
    }
}
