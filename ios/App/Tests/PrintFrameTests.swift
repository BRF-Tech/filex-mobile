import Network
import WebKit
import XCTest

/// May the app's page frame a server's print page? The server names the app's
/// origin in `frame-ancestors`; only a real WKWebView says whether it is heeded.
@MainActor final class PrintFrameTests: XCTestCase {
    /// The origin the app's page has (Capacitor), with a page that frames `frame`.
    private final class Shell: NSObject, WKURLSchemeHandler, WKScriptMessageHandler {
        let frame: String
        var heard: () -> Void = {}
        init(_ frame: String) { self.frame = frame }

        func webView(_ webView: WKWebView, start task: WKURLSchemeTask) {
            let page = """
            <script>addEventListener('message', (e) => webkit.messageHandlers.heard.postMessage(String(e.data)))</script><iframe src="\(frame)"></iframe>
            """
            let headers = ["Content-Type": "text/html"]
            task.didReceive(HTTPURLResponse(url: task.request.url!, statusCode: 200, httpVersion: "HTTP/1.1", headerFields: headers)!)
            task.didReceive(Data(page.utf8))
            task.didFinish()
        }
        func webView(_ webView: WKWebView, stop task: WKURLSchemeTask) {}
        func userContentController(_ controller: WKUserContentController, didReceive message: WKScriptMessage) {
            if message.body as? String == "framed" { heard() }
        }
    }

    /// One page with this `frame-ancestors`, on this phone's own loopback.
    private func server(_ ancestors: String) async throws -> NWListener {
        let listener = try NWListener(using: .tcp, on: .any)
        listener.newConnectionHandler = { connection in
            connection.start(queue: .main)
            connection.receive(minimumIncompleteLength: 1, maximumLength: 65536) { _, _, _, _ in
                let page = "<script>parent.postMessage('framed', '*')</script>"
                let answer = "HTTP/1.1 200 OK\r\nContent-Type: text/html\r\nContent-Length: \(page.utf8.count)\r\n"
                    + "Content-Security-Policy: script-src 'unsafe-inline'; frame-ancestors \(ancestors)\r\nConnection: close\r\n\r\n" + page
                connection.send(content: Data(answer.utf8), completion: .contentProcessed { _ in connection.cancel() })
            }
        }
        let ready = expectation(description: "listening")
        listener.stateUpdateHandler = { if case .ready = $0 { ready.fulfill() } }
        listener.start(queue: .main)
        await fulfillment(of: [ready], timeout: 20)
        return listener
    }

    private func frames(_ ancestors: String, within seconds: Double) async throws -> Bool {
        let listener = try await server(ancestors)
        defer { listener.cancel() }
        let shell = Shell("http://127.0.0.1:\(try XCTUnwrap(listener.port).rawValue)/_print/")
        let configuration = WKWebViewConfiguration()
        configuration.setURLSchemeHandler(shell, forURLScheme: "capacitor")
        configuration.userContentController.add(shell, name: "heard")
        let view = WKWebView(frame: CGRect(x: 0, y: 0, width: 300, height: 300), configuration: configuration)
        let heard = expectation(description: "the frame ran")
        heard.assertForOverFulfill = false
        shell.heard = { heard.fulfill() }
        view.load(URLRequest(url: URL(string: "capacitor://localhost/")!))
        return await XCTWaiter().fulfillment(of: [heard], timeout: seconds) == .completed
    }

    func testTheAppsPageMayFrameThePrintPage() async throws {
        // A busy machine can lose a page's first start: a new view is tried again.
        for _ in 0..<3 {
            if try await frames("'self' app://filex capacitor://localhost https://localhost", within: 40) { return }
        }
        XCTFail("the page was not framed")
    }

    func testAnotherListKeepsItOut() async throws {
        let framed = try await frames("'self' https://home.example.com", within: 10)
        XCTAssertFalse(framed)
    }
}
