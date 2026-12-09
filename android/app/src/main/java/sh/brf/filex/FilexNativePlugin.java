package sh.brf.filex;

import android.content.ClipData;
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

    @Override
    public void load() {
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

    private SecretKey key() throws Exception {
        KeyStore ks = KeyStore.getInstance(KEYSTORE);
        ks.load(null);
        if (ks.containsAlias(KEY_ALIAS)) {
            return ((KeyStore.SecretKeyEntry) ks.getEntry(KEY_ALIAS, null)).getSecretKey();
        }
        KeyGenerator kg = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE);
        kg.init(new KeyGenParameterSpec.Builder(KEY_ALIAS, KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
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

    @PluginMethod
    public void saveToken(PluginCall call) {
        String account = call.getString("account");
        String token = call.getString("token");
        if (account == null || token == null) {
            call.reject("account and token required");
            return;
        }
        try {
            Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
            c.init(Cipher.ENCRYPT_MODE, key());
            byte[] ct = c.doFinal(token.getBytes(StandardCharsets.UTF_8));
            String v = Base64.encodeToString(c.getIV(), Base64.NO_WRAP) + ":" + Base64.encodeToString(ct, Base64.NO_WRAP);
            if (!prefs().edit().putString(prefKey(account), v).commit()) throw new IllegalStateException("not written");
            call.resolve();
        } catch (Exception e) {
            call.reject("keystore unavailable", e);
        }
    }

    @PluginMethod
    public void loadToken(PluginCall call) {
        String account = call.getString("account");
        JSObject ret = new JSObject();
        try {
            String v = account == null ? null : prefs().getString(prefKey(account), null);
            if (v == null) {
                ret.put("token", JSObject.NULL);
                call.resolve(ret);
                return;
            }
            String[] parts = v.split(":", 2);
            Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
            c.init(Cipher.DECRYPT_MODE, key(), new GCMParameterSpec(128, Base64.decode(parts[0], Base64.NO_WRAP)));
            ret.put("token", new String(c.doFinal(Base64.decode(parts[1], Base64.NO_WRAP)), StandardCharsets.UTF_8));
            call.resolve(ret);
        } catch (Exception e) {
            // A key that no longer opens the stored value (restored from
            // another device, keystore reset) means: sign in again.
            ret.put("token", JSObject.NULL);
            call.resolve(ret);
        }
    }

    @PluginMethod
    public void deleteToken(PluginCall call) {
        String account = call.getString("account");
        try {
            if (account != null) prefs().edit().remove(prefKey(account)).commit();
            call.resolve();
        } catch (Exception e) {
            call.reject("delete failed", e);
        }
    }
}
