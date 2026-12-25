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
        noMicrophone = NoMicrophone(webView?.uiDelegate)
        webView?.uiDelegate = noMicrophone
    }
}

/// ⚠ The microphone is for the video a person takes with the system's camera. The page has the camera only
/// (a code to scan, pictures for an app of the server), also once the person allowed the microphone.
/// Everything else goes to the delegate there was.
final class NoMicrophone: NSObject, WKUIDelegate {
    private nonisolated(unsafe) let first: NSObjectProtocol?

    init(_ first: WKUIDelegate?) { self.first = first }

    static func decision(_ type: WKMediaCaptureType) -> WKPermissionDecision { type == .camera ? .grant : .deny }

    @objc(webView:requestMediaCapturePermissionForOrigin:initiatedByFrame:type:decisionHandler:)
    func webView(_ webView: WKWebView, requestMediaCapturePermissionFor origin: WKSecurityOrigin, initiatedByFrame frame: WKFrameInfo,
                 type: WKMediaCaptureType, decisionHandler: @escaping @MainActor (WKPermissionDecision) -> Void) {
        decisionHandler(Self.decision(type))
    }

    override func responds(to selector: Selector!) -> Bool {
        super.responds(to: selector) || first?.responds(to: selector) == true
    }

    override func forwardingTarget(for selector: Selector!) -> Any? {
        first?.responds(to: selector) == true ? first : super.forwardingTarget(for: selector)
    }
}
