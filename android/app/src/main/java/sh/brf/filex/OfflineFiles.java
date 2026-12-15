package sh.brf.filex;

import java.io.*;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.util.*;

/** Single-file port of mgarmash/filex-android's account-scoped PinRoots and
 * DownloadTest contract (91250c13, MIT, res/raw/filex_android_license.txt).
 * Remote paths are metadata, never local paths. Only issue session handles. */
final class OfflineFiles {
    record Item(String fileId, String path, File file) {}
    private final File pins, cache;
    private final Map<String, Item> handles = new HashMap<>();
    private String active;
    private long generation;

    OfflineFiles(File filesDir, File cacheDir) {
        pins = new File(filesDir, "pins");
        cache = new File(cacheDir, "downloads");
    }

    synchronized void activate(String account) {
        active = account;
        generation++;
        handles.clear();
    }

    private void requireActive(String account) throws IOException {
        if (account == null || !account.equals(active)) throw new IOException("locked");
    }

    synchronized long session(String account) throws IOException {
        requireActive(account);
        return generation;
    }

    private static String digest(String value) {
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
            return Base64.getUrlEncoder().withoutPadding().encodeToString(hash);
        } catch (java.security.NoSuchAlgorithmException impossible) { throw new AssertionError(impossible); }
    }

    private static File root(File base, String account) { return new File(base, digest(account)); }

    static URI endpoint(String server, String path) throws IOException {
        URI base = URI.create(server);
        String host = base.getHost();
        boolean loopback = "localhost".equals(host) || "127.0.0.1".equals(host);
        if (host == null || base.getUserInfo() != null || base.getRawQuery() != null || base.getRawFragment() != null
            || !("https".equals(base.getScheme()) || (loopback && "http".equals(base.getScheme())))) {
            throw new IOException("invalid server");
        }
        return URI.create(server + (server.endsWith("/") ? "" : "/") + "api/files/manager?action=download&path="
            + URLEncoder.encode(path, "UTF-8").replace("+", "%20"));
    }

    private static void fetch(URI uri, String token, File target) throws IOException {
        if (token == null || token.isEmpty()) throw new IOException("missing token");
        HttpURLConnection http = (HttpURLConnection) uri.toURL().openConnection();
        try {
            http.setInstanceFollowRedirects(false);
            http.setUseCaches(false);
            http.setConnectTimeout(15000);
            http.setReadTimeout(30000);
            http.setRequestProperty("Accept-Encoding", "identity");
            http.setRequestProperty("Authorization", "Bearer " + token);
            if (http.getResponseCode() != 200) throw new IOException("download rejected");
            long length = http.getContentLengthLong();
            try (InputStream in = http.getInputStream()) {
                long written = Files.copy(in, target.toPath());
                if (length >= 0 && written != length) throw new IOException("truncated");
            }
        } finally { http.disconnect(); }
    }

    Item download(long expectedSession, String account, String server, String token, String path, String name, boolean pin) throws IOException {
        if (name == null || name.trim().isEmpty() || name.equals(".") || name.equals("..")
            || name.matches("(?s).*[\\p{Cntrl}/\\\\].*") || path == null || path.isEmpty()) throw new IOException("invalid name");
        URI uri = endpoint(server, path);
        long session;
        File staging;
        File dir = root(pin ? pins : cache, account);
        synchronized (this) {
            requireActive(account);
            session = generation;
            if (session != expectedSession) throw new IOException("session changed");
            Files.createDirectories(dir.toPath());
            staging = Files.createTempDirectory(dir.toPath(), ".partial-").toFile();
        }
        try {
            File data = new File(staging, "data");
            Files.createDirectory(data.toPath());
            fetch(uri, token, new File(data, name));
            try (DataOutputStream meta = new DataOutputStream(new FileOutputStream(new File(staging, "meta")))) {
                meta.writeUTF(path);
                meta.writeUTF(name);
            }
            synchronized (this) {
                if (generation != session) throw new IOException("account changed");
                File dest = new File(dir, UUID.randomUUID().toString());
                Files.move(staging.toPath(), dest.toPath(), StandardCopyOption.ATOMIC_MOVE);
                if (pin) {
                    for (Item old : list(account)) {
                        if (old.path.equals(path) && !folder(old).equals(dest)) remove(account, old.fileId);
                    }
                }
                return issue(path, new File(new File(dest, "data"), name));
            }
        } finally { erase(staging); }
    }

    private Item issue(String path, File file) {
        for (Item item : handles.values()) if (item.file.equals(file)) return item;
        Item item = new Item(UUID.randomUUID().toString(), path, file);
        handles.put(item.fileId, item);
        return item;
    }

    synchronized List<Item> list(String account) throws IOException {
        requireActive(account);
        List<Item> items = new ArrayList<>();
        File[] dirs = root(pins, account).listFiles();
        if (dirs == null) return items;
        for (File dir : dirs) {
            if (dir.getName().startsWith(".")) continue;
            try (DataInputStream meta = new DataInputStream(new FileInputStream(new File(dir, "meta")))) {
                String path = meta.readUTF();
                File data = new File(dir, "data");
                File file = new File(data, meta.readUTF());
                if (file.isFile() && data.equals(file.getCanonicalFile().getParentFile())) items.add(issue(path, file));
            }
        }
        return items;
    }

    synchronized File resolve(String id) throws IOException {
        Item item = handles.get(id);
        if (item == null || !item.file.isFile()) throw new IOException("file unavailable");
        return item.file;
    }

    private static File folder(Item item) { return item.file.getParentFile().getParentFile(); }

    synchronized void remove(String account, String id) throws IOException {
        requireActive(account);
        Item item = handles.get(id);
        if (item == null || !folder(item).getParentFile().equals(root(pins, account))) throw new IOException("not a pin");
        handles.remove(id);
        erase(folder(item));
    }

    synchronized void forget(String account) throws IOException {
        if (account.equals(active)) activate(null);
        erase(root(pins, account));
        erase(root(cache, account));
    }

    private static void erase(File file) throws IOException {
        File[] children = file.listFiles();
        if (children != null) for (File child : children) erase(child);
        Files.deleteIfExists(file.toPath());
    }
}
