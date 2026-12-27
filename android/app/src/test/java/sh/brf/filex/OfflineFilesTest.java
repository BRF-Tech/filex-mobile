package sh.brf.filex;

import java.io.*;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.*;
import org.junit.rules.TemporaryFolder;
import static org.junit.Assert.*;

public class OfflineFilesTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();
    private final AtomicInteger hits = new AtomicInteger();
    private Server server;
    private String base;
    private OfflineFiles files;
    private File home, cache;
    private volatile int status = 200;
    private volatile String request, authorization;

    /**
     * One route over a loopback socket, one request per connection. The JDK's
     * com.sun.net.httpserver is not on the Android unit-test classpath (test
     * sources compile against android.jar), so the test speaks HTTP/1.1 itself.
     */
    private final class Server implements Closeable {
        private final ServerSocket socket = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());

        Server() throws IOException {
            Thread thread = new Thread(this::serve, "offline-files-test-server");
            thread.setDaemon(true);
            thread.start();
        }

        int port() { return socket.getLocalPort(); }

        private void serve() {
            while (!socket.isClosed()) {
                try (Socket client = socket.accept()) {
                    client.setSoTimeout(5000);
                    BufferedReader in = new BufferedReader(new InputStreamReader(client.getInputStream(), StandardCharsets.ISO_8859_1));
                    String line = in.readLine();
                    if (line == null) continue;
                    String auth = null;
                    for (String header = in.readLine(); header != null && !header.isEmpty(); header = in.readLine()) {
                        int colon = header.indexOf(':');
                        if (colon > 0 && header.substring(0, colon).trim().equalsIgnoreCase("Authorization")) {
                            auth = header.substring(colon + 1).trim();
                        }
                    }
                    String[] parts = line.split(" ");
                    request = parts.length > 1 ? parts[1] : "";
                    authorization = auth;
                    hits.incrementAndGet();
                    int code = status;
                    StringBuilder head = new StringBuilder("HTTP/1.1 ").append(code).append(" Test\r\n");
                    if (code == 302) head.append("Location: ").append(base).append("/other\r\n");
                    head.append("Content-Length: 3\r\nConnection: close\r\n\r\n");
                    OutputStream out = client.getOutputStream();
                    out.write(head.toString().getBytes(StandardCharsets.ISO_8859_1));
                    out.write(new byte[]{1, 2, 3});
                    out.flush();
                } catch (IOException closed) {
                    // The test closed the listening socket, or a client went away.
                }
            }
        }

        @Override public void close() throws IOException { socket.close(); }
    }

    @Before public void setup() throws Exception {
        home = tmp.newFolder("home");
        cache = tmp.newFolder("cache");
        files = new OfflineFiles(home, cache);
        files.activate("a");
        server = new Server();
        base = "http://127.0.0.1:" + server.port() + "/filex";
    }

    @After public void close() throws IOException { server.close(); }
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
    /** The app's files folder as Android hands it over can be a link to the real one: pins still list. */
    @Test public void pinsListThroughALinkedFilesFolder() throws Exception {
        File linked = new File(tmp.getRoot(), "linked-home");
        Files.createSymbolicLink(linked.toPath(), home.toPath());
        files = new OfflineFiles(linked, cache);
        files.activate("a");
        OfflineFiles.Item item = download(true);
        assertEquals(1, files.list("a").size());
        assertEquals(item.fileId(), files.list("a").get(0).fileId());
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
        for (String address : new String[]{"ftp://example.org", "https://user@example.org", "https://example.org/?x", "file:///x"})
            denied(() -> OfflineFiles.endpoint(address, "Files://file"));
        // An http account downloads over http: the address is the person's choice.
        assertEquals("http://192.168.1.10:5212/api/files/manager?action=download&path=Files%3A%2F%2Ffile",
            OfflineFiles.endpoint("http://192.168.1.10:5212", "Files://file").toString());
        denied(() -> files.resolve("/data/user/0"));
        assertEquals(0, hits.get());
    }
    @Test public void sweepTakesOnlyOldCopiesNeverPins() throws Exception {
        OfflineFiles.Item pin = download(true), copy = download(false);
        File copyEntry = copy.file().getParentFile().getParentFile();
        long day = 24L * 60 * 60 * 1000, now = System.currentTimeMillis();
        assertEquals(0, files.sweepCache(day));
        assertTrue(copy.file().exists());
        try (java.util.stream.Stream<java.nio.file.Path> all = Files.walk(copyEntry.toPath())) {
            all.forEach(p -> assertTrue(p.toFile().setLastModified(now - 2 * day)));
        }
        assertEquals(1, OfflineFiles.sweep(new File(cache, "downloads"), day, now));
        assertFalse(copyEntry.exists());
        assertTrue(pin.file().exists());
        // A share copied in this run (newer than the start) stays.
        File share = tmp.newFolder("share"), old = new File(share, "old"), fresh = new File(share, "fresh");
        assertTrue(old.mkdir() && fresh.mkdir());
        assertTrue(old.setLastModified(now - 2 * day));
        assertEquals(1, OfflineFiles.sweepEntries(share, day, now));
        assertFalse(old.exists());
        assertTrue(fresh.exists());
    }

    @Test public void theLogSaysWhyWithoutNamesOrAddresses() {
        assertEquals("IOException: truncated", OfflineFiles.why(new IOException("truncated")));
        assertEquals("NoSuchFileException", OfflineFiles.why(new java.nio.file.NoSuchFileException("/data/private name.txt")));
        assertEquals("IOException: unexpected end of stream",
            OfflineFiles.why(new IOException("unexpected end of stream on Connection{files.example.org:443}")));
        assertEquals("IOException: write failed: ENOSPC (No space left < FileNotFoundException",
            OfflineFiles.why(new IOException("write failed: ENOSPC (No space left on device)", new FileNotFoundException("/data/x"))));
    }
}
