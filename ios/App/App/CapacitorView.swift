import SwiftUI
import Capacitor
import WebKit

public struct CapacitorView: UIViewControllerRepresentable {
    public func makeUIViewController(context: Context) -> CAPBridgeViewController {
        FilexBridgeViewController()
    }

    public func updateUIViewController(_ vc: CAPBridgeViewController, context: Context) {}
}

/// Registers the app's own plugin before the page loads.
class FilexBridgeViewController: CAPBridgeViewController {
    private var noMicrophone: NoMicrophone?

    override func capacitorDidLoad() {
        bridge?.registerPluginInstance(FilexNativePlugin())
        noMicrophone = NoMicrophone(webView?.uiDelegate, page: bridge?.config.localURL)
        webView?.uiDelegate = noMicrophone
    }
}

/// ⚠ The microphone is for the video a person takes with the system's camera. The app's own page has the
/// camera only (a code to scan, pictures for an app of the server), also once the person allowed the
/// microphone. A frame in it, which may show an app of the server, and any other page have neither.
/// Everything else goes to the delegate there was.
final class NoMicrophone: NSObject, WKUIDelegate {
    private nonisolated(unsafe) let first: NSObjectProtocol?

    private let page: URL?

    init(_ first: WKUIDelegate?, page: URL?) {
        self.first = first
        self.page = page
    }

    func decision(_ type: WKMediaCaptureType, mainFrame: Bool, scheme: String, host: String) -> WKPermissionDecision {
        guard type == .camera, mainFrame, let page, scheme == page.scheme, host == page.host else { return .deny }
        return .grant
    }

    @objc(webView:requestMediaCapturePermissionForOrigin:initiatedByFrame:type:decisionHandler:)
    func webView(_ webView: WKWebView, requestMediaCapturePermissionFor origin: WKSecurityOrigin, initiatedByFrame frame: WKFrameInfo,
                 type: WKMediaCaptureType, decisionHandler: @escaping @MainActor (WKPermissionDecision) -> Void) {
        decisionHandler(decision(type, mainFrame: frame.isMainFrame, scheme: origin.protocol, host: origin.host))
    }

    override func responds(to selector: Selector!) -> Bool {
        super.responds(to: selector) || first?.responds(to: selector) == true
    }

    override func forwardingTarget(for selector: Selector!) -> Any? {
        first?.responds(to: selector) == true ? first : super.forwardingTarget(for: selector)
    }
}
