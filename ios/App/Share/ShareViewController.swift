import UIKit
import UniformTypeIdentifiers

final class ShareViewController: UIViewController {
    private let button = UIButton(type: .system)
    private let label = UILabel()
    private var started = false

    override func viewDidLoad() {
        super.viewDidLoad()
        view.backgroundColor = .systemBackground
        label.text = AppGroup.say("share_preparing", "Preparing files…", "Dosyalar hazırlanıyor…")
        label.textAlignment = .center
        label.numberOfLines = 0
        button.setTitle(AppGroup.say("share_done", "Done", "Bitti"), for: .normal)
        button.isEnabled = false
        button.addTarget(self, action: #selector(done), for: .touchUpInside)
        let stack = UIStackView(arrangedSubviews: [label, button])
        stack.axis = .vertical
        stack.spacing = 16
        stack.translatesAutoresizingMaskIntoConstraints = false
        view.addSubview(stack)
        NSLayoutConstraint.activate([
            stack.leadingAnchor.constraint(equalTo: view.layoutMarginsGuide.leadingAnchor),
            stack.trailingAnchor.constraint(equalTo: view.layoutMarginsGuide.trailingAnchor),
            stack.centerYAnchor.constraint(equalTo: view.centerYAnchor)
        ])
    }

    override func viewDidAppear(_ animated: Bool) {
        super.viewDidAppear(animated)
        guard !started else { return }
        started = true
        let providers = (extensionContext?.inputItems as? [NSExtensionItem] ?? []).flatMap { $0.attachments ?? [] }
        guard let inbox = try? ShareInbox() else { finish(false); return }
        inbox.skipped = max(0, providers.count - ShareInbox.limit)
        collect(providers.prefix(ShareInbox.limit), into: inbox)
    }

    private func collect(_ providers: ArraySlice<NSItemProvider>, into inbox: ShareInbox) {
        guard let provider = providers.first else {
            do {
                try inbox.publish()
                finish(inbox.count > 0)
            } catch { finish(false) }
            return
        }
        let next = { DispatchQueue.main.async { self.collect(providers.dropFirst(), into: inbox) } }
        if provider.hasItemConformingToTypeIdentifier(UTType.fileURL.identifier) {
            provider.loadItem(forTypeIdentifier: UTType.fileURL.identifier, options: nil) { item, _ in
                do {
                    guard let url = item as? URL else { throw CocoaError(.fileReadUnknown) }
                    let scoped = url.startAccessingSecurityScopedResource()
                    defer { if scoped { url.stopAccessingSecurityScopedResource() } }
                    try inbox.append(url)
                } catch { inbox.skipped += 1 }
                next()
            }
        } else if let type = provider.registeredTypeIdentifiers.first(where: { UTType($0)?.conforms(to: .data) == true }) {
            provider.loadFileRepresentation(forTypeIdentifier: type) { url, _ in
                do {
                    guard let url else { throw CocoaError(.fileReadUnknown) }
                    try inbox.append(url, suggestedName: provider.suggestedName)
                } catch { inbox.skipped += 1 }
                next()
            }
        } else {
            inbox.skipped += 1
            next()
        }
    }

    private func finish(_ success: Bool) {
        label.text = success
            ? AppGroup.say("share_ready", "Open filex to choose a folder and upload.", "Klasör seçip yüklemek için filex'i aç.")
            : AppGroup.say("share_failed", "Could not prepare files for filex.", "Dosyalar filex için hazırlanamadı.")
        button.isEnabled = true
    }

    @objc private func done() {
        extensionContext?.completeRequest(returningItems: nil, completionHandler: nil)
    }
}
