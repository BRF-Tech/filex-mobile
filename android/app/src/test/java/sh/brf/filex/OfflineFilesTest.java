package sh.brf.filex;

import com.sun.net.httpserver.HttpServer;
import java.io.*;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.*;
import org.junit.rules.TemporaryFolder;
import static org.junit.Assert.*;

public class OfflineFilesTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();
    private final AtomicInteger hits = new AtomicInteger();
    private HttpServer server;
    private String base;
    private OfflineFiles files;
    private File home, cache;
    private volatile int status = 200;
    private volatile String request, authorization;

    @Before public void setup() throws Exception {
        home = tmp.newFolder("home");
        cache = tmp.newFolder("cache");
        files = new OfflineFiles(home, cache);
        files.activate("a");
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        base = "http://127.0.0.1:" + server.getAddress().getPort() + "/filex";
        server.createContext("/", exchange -> {
            hits.incrementAndGet();
            request = exchange.getRequestURI().toASCIIString();
            authorization = exchange.getRequestHeaders().getFirst("Authorization");
            if (status == 302) exchange.getResponseHeaders().set("Location", base + "/other");
            exchange.sendResponseHeaders(status, 3);
            try (OutputStream out = exchange.getResponseBody()) { out.write(new byte[]{1,2,3}); }
        });
        server.start();
    }

    @After public void close() { server.stop(0); }
    private OfflineFiles.Item download(boolean pin) throws Exception {
        return files.download(files.session("a"), "a", base, "test", "Files://a & b", "a & b", pin);
    }
    interface Operation { void run() throws Exception; }
    private void denied(Operation operation) throws Exception {
        try { operation.run(); fail("unexpected success"); } catch (IOException expected) { }
    }

    @Test public void requestAndPersistence() throws Exception {
        OfflineFiles.Item item = download(true);
        assertEquals("/filex/api/files/manager?action=download&path=Files%3A%2F%2Fa%20%26%20b", request);
        assertEquals("Bearer test", authorization);
        assertArrayEquals(new byte[]{1,2,3}, Files.readAllBytes(files.resolve(item.fileId()).toPath()));
        files = new OfflineFiles(home, cache);
        denied(() -> files.list("a"));
        files.activate("a");
        denied(() -> files.resolve(item.fileId()));
        assertEquals(item.file(), files.list("a").get(0).file());
    }
    @Test public void isolateAccountsAndForget() throws Exception {
        OfflineFiles.Item item = download(true), temporary = download(false);
        assertEquals(1, files.list("a").size());
        files.activate("b");
        assertTrue(files.list("b").isEmpty());
        denied(() -> files.resolve(item.fileId()));
        denied(() -> files.list("a"));
        denied(() -> download(true));
        files.forget("a");
        assertFalse(item.file().exists());
        assertFalse(temporary.file().exists());
    }
    @Test public void noRedirectsOrPartialReplacement() throws Exception {
        OfflineFiles.Item item = download(true);
        for (int code : new int[]{302, 206, 401}) {
            status = code;
            denied(() -> download(true));
            assertEquals(item, files.list("a").get(0));
        }
        assertEquals(4, hits.get());
    }
    @Test public void replaceAndRemove() throws Exception {
        OfflineFiles.Item old = download(true), current = download(true);
        assertEquals(1, files.list("a").size());
        denied(() -> files.resolve(old.fileId()));
        files.remove("a", current.fileId());
        denied(() -> files.resolve(current.fileId()));
        assertTrue(files.list("a").isEmpty());
    }
    @Test public void queuedTransferCannotSurviveSignOut() throws Exception {
        long session = files.session("a");
        files.forget("a");
        files.activate("a");
        denied(() -> files.download(session, "a", base, "test", "Files://x", "x", true));
        assertEquals(0, hits.get());
    }
    @Test public void validateBeforeNetwork() throws Exception {
        for (String name : new String[]{"..", "../photo", "a\\\\b", "", "bad\nname"})
            denied(() -> files.download(files.session("a"), "a", base, "test", "Files://file", name, true));
        for (String address : new String[]{"http://example.org", "https://user@example.org", "https://example.org/?x", "file:///x"})
            denied(() -> OfflineFiles.endpoint(address, "Files://file"));
        denied(() -> files.resolve("/data/user/0"));
        assertEquals(0, hits.get());
    }
}
