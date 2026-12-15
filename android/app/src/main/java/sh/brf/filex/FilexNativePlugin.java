package sh.brf.filex;

import android.content.ClipData;
import android.hardware.biometrics.BiometricPrompt;
import android.os.CancellationSignal;
import android.os.Handler;
import android.os.Looper;
import android.webkit.MimeTypeMap;
import android.webkit.RenderProcessGoneDetail;
import android.webkit.WebView;
import androidx.core.content.FileProvider;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import android.content.ContentResolver;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.provider.OpenableColumns;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.Base64;

import com.getcapacitor.JSArray;
import com.getcapacitor.JSObject;
import com.getcapacitor.Plugin;
import com.getcapacitor.PluginCall;
import com.getcapacitor.PluginMethod;
import com.getcapacitor.WebViewListener;
import com.getcapacitor.annotation.CapacitorPlugin;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

/**
 * The app's native half: what the WebView cannot do.
 *
 * 1. "Share to filex" - ACTION_SEND / ACTION_SEND_MULTIPLE from any app. The
 *    shared content:// URIs are readable only while the share lasts, so each
 *    one is copied into the app's cache at once; the page is told ("shared")
 *    and collects them with takeShared(). The upload itself is the explorer's.
 * 2. The account token, encrypted with an AES-GCM key that lives in the
 *    Android Keystore (non-exportable), the ciphertext in private
 *    SharedPreferences. No keystore, no stored token (the page keeps it in
 *    memory and says so), as the desktop app refuses to write one in clear.
 */
@CapacitorPlugin(name = "FilexNative")
public class FilexNativePlugin extends Plugin {

    private static final String SHARE_DIR = "share";
    private static final String CONSUMED = "sh.brf.filex.consumed";
    private static final String KEYSTORE = "AndroidKeyStore";
    private static final String KEY_ALIAS = "filex.token.v1";
    private static final String PREFS = "filex.tokens";

    private final Object lock = new Object();
    private final JSArray pendingFiles = new JSArray();
    private int pendingSkipped = 0;
    private OfflineFiles offline;
    private final ExecutorService downloads = Executors.newSingleThreadExecutor();
    private volatile CancellationSignal prompt;
    private volatile String server;
    private long operation;

    @Override
    public void load() {
        offline = new OfflineFiles(getContext().getFilesDir(), getContext().getCacheDir());
        getBridge().addWebViewListener(new RendererWatch(this::rendererGone));
        handleShare(getActivity().getIntent());
    }

    @Override
    protected void handleOnNewIntent(Intent intent) {
        super.handleOnNewIntent(intent);
        handleShare(intent);
    }

    // ---------------------------------------------------------------- share

    private void handleShare(Intent intent) {
        if (intent == null) return;
        String action = intent.getAction();
        if (!Intent.ACTION_SEND.equals(action) && !Intent.ACTION_SEND_MULTIPLE.equals(action)) return;
        // An activity recreated (rotation, process restore) gets the same
        // intent again; a share is taken once.
        if (intent.getBooleanExtra(CONSUMED, false)) return;
        intent.putExtra(CONSUMED, true);

        final List<Uri> uris = sharedUris(intent);
        final String fallbackType = intent.getType();
        final ContentResolver cr = getContext().getContentResolver();
        new Thread(() -> {
            JSArray files = new JSArray();
            int skipped = 0;
            for (Uri uri : uris) {
                try {
                    if (!"content".equals(uri.getScheme()) || (getContext().getPackageName() + ".fileprovider").equals(uri.getAuthority())) {
                        skipped++;
                        continue;
                    }
                    files.put(copyToCache(cr, uri, fallbackType));
                } catch (Exception e) {
                    skipped++;
                }
            }
            if (uris.isEmpty()) skipped++; // text-only shares carry no file
            synchronized (lock) {
                for (int i = 0; i < files.length(); i++) pendingFiles.put(files.opt(i));
                pendingSkipped += skipped;
            }
            notifyListeners("shared", new JSObject(), true);
        }, "filex-share").start();
    }

    @SuppressWarnings("deprecation")
    private static List<Uri> sharedUris(Intent intent) {
        Set<Uri> out = new LinkedHashSet<>();
        if (Intent.ACTION_SEND.equals(intent.getAction())) {
            Uri one = Build.VERSION.SDK_INT >= 33
                ? intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri.class)
                : intent.getParcelableExtra(Intent.EXTRA_STREAM);
            if (one != null) out.add(one);
        } else {
            ArrayList<Uri> many = Build.VERSION.SDK_INT >= 33
                ? intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri.class)
                : intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM);
            if (many != null) out.addAll(many);
        }
        ClipData clip = intent.getClipData();
        if (clip != null) {
            for (int i = 0; i < clip.getItemCount(); i++) {
                Uri u = clip.getItemAt(i).getUri();
                if (u != null) out.add(u);
            }
        }
        return new ArrayList<>(out);
    }

    private JSObject copyToCache(ContentResolver cr, Uri uri, String fallbackType) throws Exception {
        String name = null;
        long size = -1;
        try (Cursor c = cr.query(uri, new String[] { OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE }, null, null, null)) {
            if (c != null && c.moveToFirst()) {
                int n = c.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                int s = c.getColumnIndex(OpenableColumns.SIZE);
                if (n >= 0 && !c.isNull(n)) name = c.getString(n);
                if (s >= 0 && !c.isNull(s)) size = c.getLong(s);
            }
        }
        String mime = cr.getType(uri);
        if (mime == null) mime = fallbackType != null ? fallbackType : "application/octet-stream";
        name = leafName(name, uri);

        File dir = new File(new File(getContext().getCacheDir(), SHARE_DIR), UUID.randomUUID().toString());
        if (!dir.mkdirs()) throw new IllegalStateException("cannot create " + dir);
        File dest = new File(dir, name);
        long written = 0;
        try (InputStream in = cr.openInputStream(uri); OutputStream out = new FileOutputStream(dest)) {
            if (in == null) throw new IllegalStateException("no stream for " + uri);
            byte[] buf = new byte[1 << 16];
            for (int r; (r = in.read(buf)) > 0; ) {
                out.write(buf, 0, r);
                written += r;
            }
        }
        JSObject f = new JSObject();
        f.put("path", dest.getAbsolutePath());
        f.put("name", name);
        f.put("mime", mime);
        f.put("size", size >= 0 ? size : written);
        return f;
    }

    /** The provider's display name reduced to a leaf; never a path, never empty. */
    private static String leafName(String raw, Uri uri) {
        String n = raw != null ? raw : uri.getLastPathSegment();
        if (n != null) {
            n = n.replace('\\', '/');
            n = n.substring(n.lastIndexOf('/') + 1).replace("\u0000", "").trim();
        }
        if (n == null || n.isEmpty() || n.equals(".") || n.equals("..")) n = "shared-" + System.currentTimeMillis();
        return n;
    }

    @PluginMethod
    public void takeShared(PluginCall call) {
        JSObject ret = new JSObject();
        synchronized (lock) {
            JSArray files = new JSArray();
            for (int i = 0; i < pendingFiles.length(); i++) files.put(pendingFiles.opt(i));
            while (pendingFiles.length() > 0) pendingFiles.remove(0);
            ret.put("files", files);
            ret.put("skipped", pendingSkipped);
            pendingSkipped = 0;
        }
        call.resolve(ret);
    }

    @PluginMethod
    public void releaseShared(PluginCall call) {
        JSArray paths = call.getArray("paths", new JSArray());
        File root = new File(getContext().getCacheDir(), SHARE_DIR);
        try {
            String rootPath = root.getCanonicalPath() + File.separator;
            for (int i = 0; i < paths.length(); i++) {
                File f = new File(paths.getString(i));
                // Only our own cached copies, never a path the page made up.
                if (!f.getCanonicalPath().startsWith(rootPath)) continue;
                File dir = f.getParentFile();
                if (f.delete() && dir != null) dir.delete();
            }
            call.resolve();
        } catch (Exception e) {
            call.reject("release failed", e);
        }
    }

    // ---------------------------------------------------------------- token

    private SecretKey key(boolean biometric) throws Exception {
        String alias = biometric ? KEY_ALIAS + ".biometric" : KEY_ALIAS;
        KeyStore ks = KeyStore.getInstance(KEYSTORE);
        ks.load(null);
        if (ks.containsAlias(alias)) {
            return ((KeyStore.SecretKeyEntry) ks.getEntry(alias, null)).getSecretKey();
        }
        KeyGenerator kg = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE);
        kg.init(new KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setUserAuthenticationRequired(biometric)
            .setKeySize(256)
            .build());
        return kg.generateKey();
    }

    private SharedPreferences prefs() {
        return getContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    private static String prefKey(String account) throws Exception {
        byte[] d = MessageDigest.getInstance("SHA-256").digest(account.getBytes(StandardCharsets.UTF_8));
        return "t." + Base64.encodeToString(d, Base64.NO_WRAP | Base64.URL_SAFE | Base64.NO_PADDING);
    }

    private interface Verified { void complete(Cipher cipher) throws Exception; }

    private synchronized long invalidate() {
        if (prompt != null) prompt.cancel();
        prompt = null;
        return ++operation;
    }

    private void verify(PluginCall call, Cipher cipher, long op, Verified success) {
        if (Build.VERSION.SDK_INT < 28) {
            call.reject("biometric unavailable");
            return;
        }
        CancellationSignal signal = new CancellationSignal();
        prompt = signal;
        getActivity().runOnUiThread(() -> {
            if (signal.isCanceled()) { call.reject("cancelled"); return; }
            try {
                BiometricPrompt dialog = new BiometricPrompt.Builder(getActivity())
                    .setTitle(getContext().getString(R.string.unlock))
                    .setDescription(call.getString("reason", getContext().getString(R.string.unlock_detail)))
                    .setNegativeButton(getContext().getString(android.R.string.cancel), getContext().getMainExecutor(),
                        (d, which) -> call.reject("cancelled"))
                    .build();
                BiometricPrompt.AuthenticationCallback callback = new BiometricPrompt.AuthenticationCallback() {
                    @Override public void onAuthenticationError(int code, CharSequence message) {
                        call.reject("biometric unavailable or cancelled");
                    }
                    @Override public void onAuthenticationSucceeded(BiometricPrompt.AuthenticationResult result) {
                        synchronized (FilexNativePlugin.this) {
                            if (operation != op) { call.reject("cancelled"); return; }
                            prompt = null;
                            try { success.complete(cipher == null ? null : result.getCryptoObject().getCipher()); }
                            catch (Exception e) { call.reject("keystore unavailable"); }
                        }
                    }
                };
                if (cipher == null) dialog.authenticate(signal, getContext().getMainExecutor(), callback);
                else dialog.authenticate(new BiometricPrompt.CryptoObject(cipher), signal, getContext().getMainExecutor(), callback);
            } catch (Exception e) { call.reject("biometric unavailable"); }
        });
    }

    @PluginMethod
    public synchronized void authenticate(PluginCall call) {
        verify(call, null, invalidate(), ignored -> {
            JSObject result = new JSObject();
            result.put("verified", true);
            call.resolve(result);
        });
    }

    @PluginMethod
    public synchronized void saveToken(PluginCall call) {
        String account = call.getString("account");
        String token = call.getString("token");
        String base = call.getString("serverUrl");
        boolean biometric = call.getBoolean("biometric", false);
        if (account == null || token == null || base == null) { call.reject("missing account"); return; }
        long op = invalidate();
        offline.activate(null);
        try {
            OfflineFiles.endpoint(base, "");
            Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
            c.init(Cipher.ENCRYPT_MODE, key(biometric));
            Verified store = authorized -> {
                authorized.updateAAD((account + "\n" + base).getBytes(StandardCharsets.UTF_8));
                byte[] ct = authorized.doFinal(token.getBytes(StandardCharsets.UTF_8));
                String value = (biometric ? "bio:" : "v2:") + Base64.encodeToString(authorized.getIV(), Base64.NO_WRAP)
                    + ":" + Base64.encodeToString(ct, Base64.NO_WRAP);
                String id = prefKey(account);
                if (!prefs().edit().putString(id, value).putString(id + ".url", base).commit()) throw new IllegalStateException();
                server = base;
                offline.activate(account);
                call.resolve();
            };
            if (biometric) verify(call, c, op, store);
            else store.complete(c);
        } catch (Exception e) { call.reject("keystore unavailable"); }
    }

    @PluginMethod
    public synchronized void loadToken(PluginCall call) {
        String account = call.getString("account");
        JSObject ret = new JSObject();
        long op = invalidate();
        offline.activate(null);
        try {
            String id = prefKey(account);
            String value = prefs().getString(id, null);
            if (value == null) {
                ret.put("token", JSObject.NULL);
                call.resolve(ret);
                return;
            }
            String base = prefs().getString(id + ".url", null);
            String[] parts = value.split(":");
            boolean biometric = parts[0].equals("bio");
            int start = parts.length == 2 ? 0 : 1; // existing PoC ciphertext
            Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
            c.init(Cipher.DECRYPT_MODE, key(biometric), new GCMParameterSpec(128, Base64.decode(parts[start], Base64.NO_WRAP)));
            Verified read = authorized -> {
                if (start == 1) authorized.updateAAD((account + "\n" + base).getBytes(StandardCharsets.UTF_8));
                ret.put("token", new String(authorized.doFinal(Base64.decode(parts[start + 1], Base64.NO_WRAP)), StandardCharsets.UTF_8));
                server = base;
                offline.activate(account);
                call.resolve(ret);
            };
            if (biometric) verify(call, c, op, read);
            else read.complete(c);
        } catch (Exception e) { call.reject("keystore unavailable"); }
    }

    @PluginMethod
    public synchronized void deleteToken(PluginCall call) {
        try {
            invalidate();
            String account = call.getString("account");
            String id = prefKey(account);
            boolean deleted = prefs().edit().remove(id).remove(id + ".url").commit();
            offline.forget(account);
            if (!deleted) throw new IllegalStateException();
            call.resolve();
        } catch (Exception e) { call.reject("delete failed"); }
    }

    @PluginMethod
    public synchronized void download(PluginCall call) {
        String base = call.getString("serverUrl");
        if (base == null || !base.equals(server)) { call.reject("server mismatch"); return; }
        String account = call.getString("account");
        long session;
        try { session = offline.session(account); }
        catch (Exception e) { call.reject("locked"); return; }
        downloads.execute(() -> {
            try {
                OfflineFiles.Item item = offline.download(session, account, base, call.getString("token"),
                    call.getString("path"), call.getString("name"), call.getBoolean("pin", false));
                JSObject result = new JSObject();
                result.put("fileId", item.fileId());
                call.resolve(result);
            } catch (Exception e) { call.reject("download failed"); }
        });
    }

    @PluginMethod
    public void listPins(PluginCall call) {
        try {
            JSArray files = new JSArray();
            for (OfflineFiles.Item item : offline.list(call.getString("account"))) {
                JSObject entry = new JSObject();
                entry.put("fileId", item.fileId());
                entry.put("path", item.path());
                entry.put("name", item.file().getName());
                entry.put("size", item.file().length());
                files.put(entry);
            }
            JSObject result = new JSObject();
            result.put("files", files);
            call.resolve(result);
        } catch (Exception e) { call.reject("pins unavailable"); }
    }

    @PluginMethod
    public void removePin(PluginCall call) {
        try {
            offline.remove(call.getString("account"), call.getString("fileId"));
            call.resolve();
        } catch (Exception e) { call.reject("remove failed"); }
    }

    @PluginMethod
    public void openFile(PluginCall call) {
        getActivity().runOnUiThread(() -> {
            JSObject result = new JSObject();
            try {
                File file = offline.resolve(call.getString("fileId"));
                Uri uri = FileProvider.getUriForFile(getContext(), getContext().getPackageName() + ".fileprovider", file);
                String name = file.getName();
                String ext = name.substring(name.lastIndexOf('.') + 1).toLowerCase(java.util.Locale.ROOT);
                String type = MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext);
                Intent view = new Intent(Intent.ACTION_VIEW).setDataAndType(uri, type == null ? "application/octet-stream" : type)
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                getActivity().startActivity(Intent.createChooser(view, null));
                result.put("shown", true);
            } catch (Exception e) { result.put("shown", false); }
            call.resolve(result);
        });
    }

    @PluginMethod
    public void openExplorer(PluginCall call) {
        getActivity().runOnUiThread(() -> {
            if (live != null) { call.reject("busy"); return; }
            live = new LiveSite(getActivity(), (shown, stopped) -> {
                live = null;
                if (stopped) liveStopped = true;
                // Answered on the next turn of the main loop: when the renderer
                // the bridge shares is gone too, rendererGone() has run by then
                // and the page that asked no longer exists.
                main.post(() -> {
                    if (bridgeGone) return;
                    liveStopped = false;
                    JSObject result = new JSObject();
                    result.put("shown", shown);
                    result.put("stopped", stopped);
                    call.resolve(result);
                });
            });
            live.open(call.getString("serverUrl"));
        });
    }

    /** Read once by the page after a restart: the live site's renderer stopped while it was open. */
    @PluginMethod
    public void takeLiveNotice(PluginCall call) {
        JSObject result = new JSObject();
        result.put("stopped", liveStopped);
        liveStopped = false;
        call.resolve(result);
    }

    private LiveSite live;
    private final Handler main = new Handler(Looper.getMainLooper());
    private volatile boolean bridgeGone;
    /** Outlives the activity, so the next page can tell the person why it started over. */
    private static volatile boolean liveStopped;

    /**
     * Every WebView of the app shares one renderer process: when it crashes
     * or the system kills it for memory, the bridge's WebView is lost with
     * the live site's, and an unhandled loss kills the whole app. The bridge
     * cannot be reused, so the activity is recreated with a new one; the page
     * starts again at Connect.
     */
    static final class RendererWatch extends WebViewListener {
        private final Runnable recover;

        RendererWatch(Runnable recover) { this.recover = recover; }

        @Override public boolean onRenderProcessGone(WebView view, RenderProcessGoneDetail detail) {
            recover.run();
            return true;
        }
    }

    private void rendererGone() {
        if (bridgeGone) return;
        bridgeGone = true;
        if (live != null) live.renderGone();
        getActivity().recreate();
    }

    @Override protected void handleOnDestroy() {
        if (live != null) live.dispose();
        invalidate();
        offline.activate(null);
        downloads.shutdownNow();
        super.handleOnDestroy();
    }
}
