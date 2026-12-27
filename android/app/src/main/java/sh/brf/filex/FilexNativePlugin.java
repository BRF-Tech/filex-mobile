package sh.brf.filex;

import android.Manifest;
import android.app.Activity;
import android.app.NotificationManager;
import android.content.ActivityNotFoundException;
import android.content.ClipData;
import android.content.ContentResolver;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.hardware.biometrics.BiometricManager;
import android.hardware.biometrics.BiometricPrompt;
import android.net.Uri;
import android.os.Build;
import android.os.CancellationSignal;
import android.os.Handler;
import android.os.LocaleList;
import android.os.Looper;
import android.provider.DocumentsContract;
import android.provider.OpenableColumns;
import android.provider.Settings;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyPermanentlyInvalidatedException;
import android.security.keystore.KeyProperties;
import android.util.Base64;
import android.util.Log;
import android.webkit.MimeTypeMap;
import android.webkit.RenderProcessGoneDetail;
import android.webkit.WebView;

import androidx.activity.result.ActivityResult;
import androidx.browser.customtabs.CustomTabsIntent;
import androidx.core.content.FileProvider;
import androidx.core.view.WindowCompat;
import androidx.core.view.WindowInsetsControllerCompat;

import com.getcapacitor.JSArray;
import com.getcapacitor.JSObject;
import com.getcapacitor.PermissionState;
import com.getcapacitor.Plugin;
import com.getcapacitor.PluginCall;
import com.getcapacitor.PluginMethod;
import com.getcapacitor.WebViewListener;
import com.getcapacitor.annotation.ActivityCallback;
import com.getcapacitor.annotation.CapacitorPlugin;
import com.getcapacitor.annotation.Permission;
import com.getcapacitor.annotation.PermissionCallback;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

import org.unifiedpush.android.connector.UnifiedPush;

import sh.brf.filex.backup.BackupCenter;
import sh.brf.filex.backup.BackupSettings;
import sh.brf.filex.backup.CameraRoll;
import sh.brf.filex.push.PushCenter;
import sh.brf.filex.sync.FolderSync;
import sh.brf.filex.sync.FolderSyncException;
import sh.brf.filex.sync.LockState;
import sh.brf.filex.transfer.BackgroundOptions;
import sh.brf.filex.transfer.UploadCenter;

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
 * 3. Folders kept on the phone (sync/FolderSync): synced both ways in the
 *    background with a key of their own, shown in the Files app.
 */
@CapacitorPlugin(
    name = "FilexNative",
    permissions = {
        @Permission(alias = "notifications", strings = { Manifest.permission.POST_NOTIFICATIONS }),
        @Permission(alias = "localNetwork", strings = { LocalNetwork.PERMISSION }),
        // The camera backup's, per Android version: an alias counts as granted
        // only with every permission in it, and asks for all of them at once.
        @Permission(alias = "photos34", strings = { Manifest.permission.READ_MEDIA_IMAGES, Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED, Manifest.permission.ACCESS_MEDIA_LOCATION }),
        @Permission(alias = "videos34", strings = { Manifest.permission.READ_MEDIA_IMAGES, Manifest.permission.READ_MEDIA_VIDEO, Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED, Manifest.permission.ACCESS_MEDIA_LOCATION }),
        @Permission(alias = "photos33", strings = { Manifest.permission.READ_MEDIA_IMAGES, Manifest.permission.ACCESS_MEDIA_LOCATION }),
        @Permission(alias = "videos33", strings = { Manifest.permission.READ_MEDIA_IMAGES, Manifest.permission.READ_MEDIA_VIDEO, Manifest.permission.ACCESS_MEDIA_LOCATION }),
        @Permission(alias = "photos29", strings = { Manifest.permission.READ_EXTERNAL_STORAGE, Manifest.permission.ACCESS_MEDIA_LOCATION }),
        @Permission(alias = "photos26", strings = { Manifest.permission.READ_EXTERNAL_STORAGE })
    }
)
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
    /**
     * The open account and its key, for the calls that name only the account
     * (backup, push, background uploads). In memory, from the lock opening
     * until the account is locked, another one opens, or the app goes away.
     */
    private record Open(String account, String token) {}
    private volatile Open open;
    private long operation;

    /** Copies made to open, share or save a file, and unclaimed shares, live this long. */
    private static final long CACHE_MAX_AGE_MS = 24L * 60 * 60 * 1000;

    @Override
    public void load() {
        offline = new OfflineFiles(getContext().getFilesDir(), getContext().getCacheDir());
        getBridge().addWebViewListener(new RendererWatch(this::rendererGone));
        uploads().setListener(state -> { notifyListeners("uploadState", state); return kotlin.Unit.INSTANCE; });
        backups().setListener(state -> { notifyListeners("backupState", state); return kotlin.Unit.INSTANCE; });
        // Before any share of this run is copied in: only older entries go.
        final long started = System.currentTimeMillis();
        downloads.execute(() -> {
            offline.sweepCache(CACHE_MAX_AGE_MS);
            OfflineFiles.sweepEntries(new File(getContext().getCacheDir(), SHARE_DIR), CACHE_MAX_AGE_MS, started);
        });
        handleShare(getActivity().getIntent());
        handleNotification(getActivity().getIntent());
    }

    @Override
    protected void handleOnNewIntent(Intent intent) {
        super.handleOnNewIntent(intent);
        handleShare(intent);
        handleNotification(intent);
    }

    /** A tapped notification: which account's, and the server's id of it; the page finds the file (it holds the key). */
    private void handleNotification(Intent intent) {
        if (intent == null || !intent.hasExtra(PushCenter.EXTRA_ACCOUNT)) return;
        // Taken once: a recreated activity gets the same intent again.
        if (intent.getBooleanExtra(CONSUMED, false)) return;
        intent.putExtra(CONSUMED, true);
        JSObject opened = new JSObject();
        opened.put("accountId", intent.getStringExtra(PushCenter.EXTRA_ACCOUNT));
        opened.put("path", "");
        opened.put("id", intent.getLongExtra(PushCenter.EXTRA_ID, 0));
        notifyListeners("notificationOpened", opened, true);
    }

    // ---------------------------------------------------------------- sign-in page

    /**
     * Opens the server's sign-in page in the system browser (a Custom Tab where
     * the browser has them), started from the app's own activity.
     * @capacitor/browser 9.0.2 starts an activity of its own first and sets the
     * listener that activity reads in onCreate only after starting it: when the
     * activity is created first (an Android 16 emulator did it on the first
     * sign-in), no page opens and the app stays on "Connecting". The
     * filex://auth link brings the app's singleTask activity back over the tab.
     */
    @PluginMethod
    public void openAuth(PluginCall call) {
        String url = call.getString("url");
        Uri uri = url == null ? null : Uri.parse(url);
        if (uri == null || !("https".equals(uri.getScheme()) || "http".equals(uri.getScheme()))) {
            call.reject("not a web address");
            return;
        }
        getActivity().runOnUiThread(() -> {
            try {
                new CustomTabsIntent.Builder().build().launchUrl(getActivity(), uri);
                call.resolve();
            } catch (ActivityNotFoundException e) {
                call.reject("no browser");
            }
        });
    }

    /**
     * Whether the app may connect to this server: false only on Android 17 and
     * later, for one on the local network that the person has not allowed
     * (LocalNetwork). `ask` puts Android's question; after two refusals Android
     * answers by itself, and only its settings change that.
     */
    @PluginMethod
    public void localNetwork(PluginCall call) {
        String to = call.getString("serverUrl");
        if (to == null) { call.reject("missing server"); return; }
        // A name is looked up: off the bridge's thread, and not behind a folder's work.
        new Thread(() -> {
            boolean allowed = !LocalNetwork.INSTANCE.blocked(getContext(), to);
            if (allowed || !call.getBoolean("ask", false)) { call.resolve(new JSObject().put("allowed", allowed)); return; }
            getActivity().runOnUiThread(() -> requestPermissionForAlias("localNetwork", call, "localNetworkAnswered"));
        }, "filex-local-network").start();
    }

    @PermissionCallback
    private void localNetworkAnswered(PluginCall call) {
        call.resolve(new JSObject().put("allowed", LocalNetwork.INSTANCE.allowed(getContext())));
    }

    /** As the phone's settings list them: the WebView's own list has English added at the end. */
    @PluginMethod
    public void phoneLanguages(PluginCall call) {
        LocaleList phone = getContext().getResources().getConfiguration().getLocales();
        JSArray languages = new JSArray();
        for (int i = 0; i < phone.size(); i++) languages.put(phone.get(i).toLanguageTag());
        call.resolve(new JSObject().put("languages", languages));
    }

    /** The language of the words said here, not on the page (Words); `strings` are the pack's for them. */
    @PluginMethod
    public void setLanguage(PluginCall call) {
        Words.speak(getContext(), call.getString("code", ""), call.getObject("strings", new JSObject()));
        call.resolve();
    }

    /** The app's own page in Android's settings: its permissions are there. */
    @PluginMethod
    public void openAppSettings(PluginCall call) {
        try {
            getActivity().startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", getContext().getPackageName(), null)));
            call.resolve();
        } catch (ActivityNotFoundException e) {
            call.reject("no settings");
        }
    }

    /** Nothing to close: the filex://auth link has already brought the app back over the tab. */
    @PluginMethod
    public void closeAuth(PluginCall call) {
        call.resolve();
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
        KeyGenParameterSpec.Builder spec = new KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setUserAuthenticationRequired(biometric)
            .setKeySize(256);
        // Android 11 and later: the screen lock's PIN, pattern or password opens
        // it too (each use asks again). Earlier: strong biometrics only.
        if (biometric && Build.VERSION.SDK_INT >= 30) {
            spec.setUserAuthenticationParameters(0, KeyProperties.AUTH_BIOMETRIC_STRONG | KeyProperties.AUTH_DEVICE_CREDENTIAL);
        }
        kg.init(spec.build());
        return kg.generateKey();
    }

    /**
     * The key that sealed a token, never a new one: removing the screen lock
     * makes Android delete a key bound to it, and a key made now could not
     * open what the old one sealed. Null when it is gone.
     */
    private SecretKey existingKey(boolean biometric) throws Exception {
        String alias = biometric ? KEY_ALIAS + ".biometric" : KEY_ALIAS;
        KeyStore ks = KeyStore.getInstance(KEYSTORE);
        ks.load(null);
        if (!ks.containsAlias(alias)) return null;
        return ((KeyStore.SecretKeyEntry) ks.getEntry(alias, null)).getSecretKey();
    }

    private SharedPreferences prefs() {
        return getContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    /**
     * The biometric key is gone for good: the phone's screen lock was removed
     * or a fingerprint or face was added or removed, and Android invalidates a
     * key bound to biometrics then. Every token sealed with it is unreadable,
     * so they go with it, and the next sign-in makes a new key. Offline files
     * stay; nothing on the server changes.
     */
    private void dropBiometricKey() {
        try {
            KeyStore ks = KeyStore.getInstance(KEYSTORE);
            ks.load(null);
            ks.deleteEntry(KEY_ALIAS + ".biometric");
        } catch (Exception ignored) { /* nothing to delete */ }
        SharedPreferences.Editor edit = prefs().edit();
        for (java.util.Map.Entry<String, ?> e : prefs().getAll().entrySet()) {
            if (e.getValue() instanceof String v && v.startsWith("bio:")) {
                edit.remove(e.getKey()).remove(e.getKey() + ".url");
            }
        }
        edit.apply();
    }

    /** A cipher for sealing with the biometric key, made anew once when Android has invalidated the old one. */
    private Cipher biometricEncryptor() throws Exception {
        Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
        try {
            c.init(Cipher.ENCRYPT_MODE, key(true));
        } catch (KeyPermanentlyInvalidatedException gone) {
            dropBiometricKey();
            c.init(Cipher.ENCRYPT_MODE, key(true));
        }
        return c;
    }

    /**
     * What the device offers for the lock: available, none-enrolled (no screen
     * lock), unavailable, or unknown (Android 9 and 10: the prompt will say).
     */
    @PluginMethod
    public void biometricStatus(PluginCall call) {
        String status;
        if (Build.VERSION.SDK_INT < 28) status = "unavailable";
        else if (Build.VERSION.SDK_INT < 30) status = "unknown";
        else {
            BiometricManager bm = getContext().getSystemService(BiometricManager.class);
            int r = bm == null ? BiometricManager.BIOMETRIC_ERROR_HW_UNAVAILABLE
                : bm.canAuthenticate(BiometricManager.Authenticators.BIOMETRIC_STRONG
                    | BiometricManager.Authenticators.DEVICE_CREDENTIAL);
            status = r == BiometricManager.BIOMETRIC_SUCCESS ? "available"
                : r == BiometricManager.BIOMETRIC_ERROR_NONE_ENROLLED ? "none-enrolled" : "unavailable";
        }
        JSObject result = new JSObject();
        result.put("status", status);
        call.resolve(result);
    }

    /**
     * The status and navigation bars over the page: light icons over a dark
     * page, and the page's top colour behind them. The page decides, as its
     * theme can differ from the system's (the explorer's theme setting). A
     * WebView that draws under the bars covers the colour; an older one keeps
     * the page between them, and the colour fills the strips.
     */
    @PluginMethod
    public void setBarStyle(PluginCall call) {
        boolean dark = call.getBoolean("dark", false);
        String color = call.getString("color", "");
        getActivity().runOnUiThread(() -> {
            android.view.Window window = getActivity().getWindow();
            WindowInsetsControllerCompat bars = WindowCompat.getInsetsController(window, window.getDecorView());
            bars.setAppearanceLightStatusBars(!dark);
            bars.setAppearanceLightNavigationBars(!dark);
            if (color != null && color.matches("#[0-9a-fA-F]{6}")) {
                window.getDecorView().setBackgroundColor(android.graphics.Color.parseColor(color));
            }
            call.resolve();
        });
    }

    /** The name the server shows for this phone's key: "filex Android - Google Pixel 8". */
    @PluginMethod
    public void deviceLabel(PluginCall call) {
        String device = deviceName();
        JSObject result = new JSObject();
        result.put("label", device.isEmpty() ? "filex Android" : "filex Android - " + device);
        call.resolve(result);
    }

    /** "Google Pixel 8"; empty when the phone does not say. */
    private static String deviceName() {
        String maker = Build.MANUFACTURER == null ? "" : Build.MANUFACTURER.trim();
        String model = Build.MODEL == null ? "" : Build.MODEL.trim();
        return model.toLowerCase(Locale.ROOT).startsWith(maker.toLowerCase(Locale.ROOT)) ? model : (maker + " " + model).trim();
    }

    /** Whether an account's stored key is sealed with the fingerprint key (the app's lock), for FolderSync. */
    public static boolean sealedWithLock(Context context, String account) {
        try {
            String value = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(prefKey(account), null);
            return value != null && value.startsWith("bio:");
        } catch (Exception e) {
            return true;
        }
    }

    /** Whether the phone keeps a key of the account, behind the lock or not. */
    public static boolean hasKey(Context context, String account) {
        try {
            return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).contains(prefKey(account));
        } catch (Exception e) {
            return false;
        }
    }

    /** The open account's key outside this class's instance, for push/PushCenter (an address can come at any time). */
    private static volatile Open held;

    /**
     * The account's key when it can be had without asking the person: the open
     * account's, or a stored one that is not behind the lock. Null otherwise.
     */
    public static String tokenAtHand(Context context, String account) {
        Open now = held;
        if (now != null && now.account().equals(account)) return now.token();
        try {
            SharedPreferences prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
            String id = prefKey(account);
            String value = prefs.getString(id, null);
            if (value == null || !value.startsWith("v2:")) return null;
            String[] parts = value.split(":");
            KeyStore ks = KeyStore.getInstance(KEYSTORE);
            ks.load(null);
            if (!ks.containsAlias(KEY_ALIAS)) return null;
            Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
            c.init(Cipher.DECRYPT_MODE, ((KeyStore.SecretKeyEntry) ks.getEntry(KEY_ALIAS, null)).getSecretKey(),
                new GCMParameterSpec(128, Base64.decode(parts[1], Base64.NO_WRAP)));
            c.updateAAD((account + "\n" + prefs.getString(id + ".url", null)).getBytes(StandardCharsets.UTF_8));
            return new String(c.doFinal(Base64.decode(parts[2], Base64.NO_WRAP)), StandardCharsets.UTF_8);
        } catch (Exception e) {
            return null;
        }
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
            call.reject("biometric unavailable", "unavailable");
            return;
        }
        CancellationSignal signal = new CancellationSignal();
        prompt = signal;
        getActivity().runOnUiThread(() -> {
            if (signal.isCanceled()) { call.reject("cancelled", "cancelled"); return; }
            try {
                BiometricPrompt.Builder builder = new BiometricPrompt.Builder(getActivity())
                    .setTitle(Words.text(getContext(), R.string.unlock))
                    .setDescription(call.getString("reason", Words.text(getContext(), R.string.unlock_detail)));
                if (Build.VERSION.SDK_INT >= 30) {
                    // The screen lock is the way out instead of a Cancel button.
                    builder.setAllowedAuthenticators(BiometricManager.Authenticators.BIOMETRIC_STRONG
                        | BiometricManager.Authenticators.DEVICE_CREDENTIAL);
                } else {
                    builder.setNegativeButton(getContext().getString(android.R.string.cancel), getContext().getMainExecutor(),
                        (d, which) -> call.reject("cancelled", "cancelled"));
                }
                BiometricPrompt dialog = builder.build();
                BiometricPrompt.AuthenticationCallback callback = new BiometricPrompt.AuthenticationCallback() {
                    // `cancelled`: the person turned the prompt away (the page
                    // says nothing was changed); `unavailable`: the system
                    // refused it (locked out after failed tries, say), in the
                    // system's own words, which are in the phone's language.
                    @Override public void onAuthenticationError(int code, CharSequence message) {
                        // The negative button has its own listener above.
                        boolean turnedAway = code == BiometricPrompt.BIOMETRIC_ERROR_USER_CANCELED
                            || code == BiometricPrompt.BIOMETRIC_ERROR_CANCELED;
                        call.reject(message == null ? "lock not opened" : message.toString(),
                            turnedAway ? "cancelled" : "unavailable");
                    }
                    @Override public void onAuthenticationSucceeded(BiometricPrompt.AuthenticationResult result) {
                        synchronized (FilexNativePlugin.this) {
                            if (operation != op) { call.reject("cancelled", "cancelled"); return; }
                            prompt = null;
                            try { success.complete(cipher == null ? null : result.getCryptoObject().getCipher()); }
                            catch (Exception e) { call.reject("keystore unavailable"); }
                        }
                    }
                };
                if (cipher == null) dialog.authenticate(signal, getContext().getMainExecutor(), callback);
                else dialog.authenticate(new BiometricPrompt.CryptoObject(cipher), signal, getContext().getMainExecutor(), callback);
            } catch (Exception e) { call.reject("biometric unavailable", "unavailable"); }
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
        held = open = null;
        offline.activate(null);
        folders().getLock().opened(null);
        try {
            OfflineFiles.endpoint(base, "");
            Cipher c;
            if (biometric) {
                try {
                    c = biometricEncryptor();
                } catch (Exception noEnrolment) {
                    // Android refuses a key bound to biometrics when none is enrolled
                    // (or the screen lock is off).
                    call.reject("no biometrics enrolled", "none-enrolled");
                    return;
                }
            } else {
                c = Cipher.getInstance("AES/GCM/NoPadding");
                c.init(Cipher.ENCRYPT_MODE, key(false));
            }
            Verified store = authorized -> {
                authorized.updateAAD((account + "\n" + base).getBytes(StandardCharsets.UTF_8));
                byte[] ct = authorized.doFinal(token.getBytes(StandardCharsets.UTF_8));
                String value = (biometric ? "bio:" : "v2:") + Base64.encodeToString(authorized.getIV(), Base64.NO_WRAP)
                    + ":" + Base64.encodeToString(ct, Base64.NO_WRAP);
                String id = prefKey(account);
                if (!prefs().edit().putString(id, value).putString(id + ".url", base).commit()) throw new IllegalStateException();
                server = base;
                held = open = new Open(account, token);
                push().opened(account, base, token);
                folders().know(account, base);
                folders().signedIn(account);
                uploads().opened(account, token);
                backups().tryLeft(account, token);
                offline.activate(account);
                folders().getLock().opened(account);
                folders().rootsChanged();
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
        held = open = null;
        offline.activate(null);
        folders().getLock().opened(null);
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
            SecretKey sealedWith = biometric ? existingKey(true) : key(false);
            if (sealedWith == null) {
                dropBiometricKey();
                call.reject("biometrics changed", "invalidated");
                return;
            }
            try {
                c.init(Cipher.DECRYPT_MODE, sealedWith, new GCMParameterSpec(128, Base64.decode(parts[start], Base64.NO_WRAP)));
            } catch (KeyPermanentlyInvalidatedException gone) {
                dropBiometricKey();
                call.reject("biometrics changed", "invalidated");
                return;
            }
            Verified read = authorized -> {
                if (start == 1) authorized.updateAAD((account + "\n" + base).getBytes(StandardCharsets.UTF_8));
                String token = new String(authorized.doFinal(Base64.decode(parts[start + 1], Base64.NO_WRAP)), StandardCharsets.UTF_8);
                ret.put("token", token);
                server = base;
                held = open = new Open(account, token);
                push().opened(account, base, token);
                folders().know(account, base);
                uploads().opened(account, token);
                backups().tryLeft(account, token);
                offline.activate(account);
                folders().getLock().opened(account);
                folders().rootsChanged();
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
            Open was = open;
            if (was != null && was.account().equals(account)) held = open = null;
            boolean deleted = prefs().edit().remove(id).remove(id + ".url").commit();
            offline.forget(account);
            folders().getLock().closed(account);
            folders().rootsChanged();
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
            } catch (Exception e) {
                Log.w("filex-files", "not downloaded: " + OfflineFiles.why(e));
                call.reject("download failed");
            }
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

    private static String mimeOf(String name) {
        int dot = name.lastIndexOf('.');
        String type = dot < 0 ? null
            : MimeTypeMap.getSingleton().getMimeTypeFromExtension(name.substring(dot + 1).toLowerCase(Locale.ROOT));
        return type == null ? "application/octet-stream" : type;
    }

    private Uri shared(File file) {
        return FileProvider.getUriForFile(getContext(), getContext().getPackageName() + ".fileprovider", file);
    }

    @PluginMethod
    public void openFile(PluginCall call) {
        getActivity().runOnUiThread(() -> {
            JSObject result = new JSObject();
            try {
                File file = offline.resolve(call.getString("fileId"));
                Intent view = new Intent(Intent.ACTION_VIEW).setDataAndType(shared(file), mimeOf(file.getName()))
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                getActivity().startActivity(Intent.createChooser(view, null));
                result.put("shown", true);
            } catch (Exception e) { result.put("shown", false); }
            call.resolve(result);
        });
    }

    /** "Share…": the file to another app through the system share sheet. */
    @PluginMethod
    public void shareFile(PluginCall call) {
        getActivity().runOnUiThread(() -> {
            JSObject result = new JSObject();
            try {
                File file = offline.resolve(call.getString("fileId"));
                Uri uri = shared(file);
                Intent send = new Intent(Intent.ACTION_SEND).setType(mimeOf(file.getName()))
                    .putExtra(Intent.EXTRA_STREAM, uri)
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                send.setClipData(ClipData.newRawUri(file.getName(), uri));
                getActivity().startActivity(Intent.createChooser(send, null));
                result.put("shown", true);
            } catch (Exception e) { result.put("shown", false); }
            call.resolve(result);
        });
    }

    /**
     * The page's save dialog (the File System Access API's
     * showSaveFilePicker, which a WebView does not have; src/save.ts puts
     * this behind it): the system's own dialog (Storage Access Framework)
     * picks where the file goes, Downloads first, and the page then writes it
     * there in pieces. No storage permission on any Android version.
     */
    private record Target(Uri uri, OutputStream out) {}
    private final Map<String, Target> targets = new ConcurrentHashMap<>();
    private final ExecutorService saves = Executors.newSingleThreadExecutor();

    @PluginMethod
    public void pickSaveTarget(PluginCall call) {
        String name = call.getString("name", "");
        if (name == null || name.trim().isEmpty() || name.matches("(?s).*[\\p{Cntrl}/\\\\].*")) {
            call.reject("invalid name");
            return;
        }
        Intent pick = new Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
            .setType(mimeOf(name)).putExtra(Intent.EXTRA_TITLE, name);
        startActivityForResult(call, pick, "picked");
    }

    @ActivityCallback
    private void picked(PluginCall call, ActivityResult result) {
        if (call == null) return;
        Intent data = result.getData();
        JSObject out = new JSObject();
        if (result.getResultCode() != Activity.RESULT_OK || data == null || data.getData() == null) {
            call.resolve(out);
            return;
        }
        String id = UUID.randomUUID().toString();
        saves.execute(() -> {
            try {
                OutputStream stream = getContext().getContentResolver().openOutputStream(data.getData(), "wt");
                if (stream == null) throw new IOException("no stream");
                targets.put(id, new Target(data.getData(), stream));
                out.put("targetId", id);
                call.resolve(out);
            } catch (Exception e) { call.reject("save failed"); }
        });
    }

    /**
     * The explorer's Download of a file on the server: the system's save
     * dialog first, then the file is fetched with the account's key and
     * written where the person chose. The copy in the cache goes right after.
     */
    @PluginMethod
    public void saveFromServer(PluginCall call) {
        String base = call.getString("serverUrl");
        if (base == null || !base.equals(server)) { call.reject("server mismatch"); return; }
        try { offline.session(call.getString("account")); }
        catch (Exception e) { call.reject("locked"); return; }
        String name = call.getString("name", "");
        if (name == null || name.trim().isEmpty() || name.matches("(?s).*[\\p{Cntrl}/\\\\].*")) {
            call.reject("invalid name");
            return;
        }
        Intent pick = new Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
            .setType(mimeOf(name)).putExtra(Intent.EXTRA_TITLE, name);
        startActivityForResult(call, pick, "pickedForServer");
    }

    @ActivityCallback
    private void pickedForServer(PluginCall call, ActivityResult result) {
        if (call == null) return;
        Intent data = result.getData();
        if (result.getResultCode() != Activity.RESULT_OK || data == null || data.getData() == null) {
            JSObject none = new JSObject();
            none.put("saved", false);
            call.resolve(none);
            return;
        }
        Uri target = data.getData();
        String account = call.getString("account");
        String base = call.getString("serverUrl");
        long session;
        try { session = offline.session(account); }
        catch (Exception e) { call.reject("locked"); return; }
        downloads.execute(() -> {
            OfflineFiles.Item item = null;
            try {
                item = offline.download(session, account, base, call.getString("token"),
                    call.getString("path"), call.getString("name"), false);
                long written = 0;
                try (InputStream in = new java.io.FileInputStream(item.file());
                     OutputStream out = getContext().getContentResolver().openOutputStream(target, "wt")) {
                    if (out == null) throw new IOException("no stream");
                    byte[] buf = new byte[1 << 16];
                    for (int r; (r = in.read(buf)) > 0; ) {
                        out.write(buf, 0, r);
                        written += r;
                    }
                }
                JSObject done = new JSObject();
                done.put("saved", true);
                done.put("bytes", written);
                call.resolve(done);
            } catch (Exception e) {
                Log.w("filex-files", "not saved: " + OfflineFiles.why(e));
                try { DocumentsContract.deleteDocument(getContext().getContentResolver(), target); }
                catch (Exception ignored) { /* the provider keeps it */ }
                call.reject("save failed");
            } finally {
                if (item != null) {
                    try { offline.discard(item.fileId()); } catch (IOException ignored) { /* the sweep takes it */ }
                }
            }
        });
    }

    @PluginMethod
    public void targetWrite(PluginCall call) {
        Target target = targets.get(call.getString("targetId", ""));
        if (target == null) { call.reject("unknown target"); return; }
        String data = call.getString("data", "");
        saves.execute(() -> {
            try {
                target.out().write(Base64.decode(data, Base64.NO_WRAP));
                call.resolve();
            } catch (Exception e) { call.reject("save failed"); }
        });
    }

    @PluginMethod
    public void targetClose(PluginCall call) {
        Target target = targets.remove(call.getString("targetId", ""));
        if (target == null) { call.reject("unknown target"); return; }
        saves.execute(() -> {
            try {
                target.out().close();
                call.resolve();
            } catch (Exception e) { call.reject("save failed"); }
        });
    }

    /** A save that failed or was stopped: the half-written file goes. */
    @PluginMethod
    public void targetAbort(PluginCall call) {
        Target target = targets.remove(call.getString("targetId", ""));
        if (target == null) { call.resolve(); return; }
        saves.execute(() -> {
            try { target.out().close(); } catch (IOException ignored) { /* deleted next */ }
            try { DocumentsContract.deleteDocument(getContext().getContentResolver(), target.uri()); }
            catch (Exception ignored) { /* the provider keeps it; nothing more to do */ }
            call.resolve();
        });
    }

    // --- Folders kept on the phone (sync/FolderSync) ------------------------

    private final ExecutorService folderWork = Executors.newSingleThreadExecutor();

    private FolderSync folders() { return FolderSync.get(getContext()); }

    private interface FolderStep { JSObject run() throws Exception; }

    /** Runs a folder call off the main thread; a FolderSyncException's code reaches the page. */
    private void folderCall(PluginCall call, String failure, FolderStep step) {
        folderWork.execute(() -> {
            try {
                JSObject result = step.run();
                if (result == null) call.resolve(); else call.resolve(result);
            } catch (FolderSyncException e) {
                call.reject(e.getMessage(), e.getCode());
            } catch (Exception e) {
                call.reject(failure);
            }
        });
    }

    /** The account the page names must be the one open now, on its own server; null when it is not. */
    private String openAccount(PluginCall call) {
        String account = call.getString("account");
        String base = call.getString("serverUrl");
        if (account == null || base == null || !base.equals(server)) return null;
        try { offline.session(account); } catch (Exception e) { return null; }
        return account;
    }

    /** Keeps a server folder on the phone: a key of its own, then a first sync. */
    @PluginMethod
    public void keepFolder(PluginCall call) {
        String account = openAccount(call);
        String token = call.getString("token");
        String path = call.getString("path");
        if (account == null || token == null || path == null) { call.reject("locked", "locked"); return; }
        String base = server;
        folderCall(call, "keep failed", () -> folders().keep(account, base, token, path, deviceName().isEmpty() ? "Android" : deviceName()));
    }

    @PluginMethod
    public void folderPins(PluginCall call) {
        String account = call.getString("account");
        if (account == null) { call.reject("missing account"); return; }
        folderCall(call, "folders unavailable", () -> folders().list(account));
    }

    @PluginMethod
    public void syncFolders(PluginCall call) {
        String account = call.getString("account");
        if (account == null) { call.reject("missing account"); return; }
        Long pinId = call.getLong("pinId");
        folderCall(call, "sync failed", () -> { folders().syncNow(account, pinId); return null; });
    }

    /** Lets a folder go; answers `removed: false` with the changes not on the server yet unless `discard`. */
    @PluginMethod
    public void releaseFolder(PluginCall call) {
        String account = openAccount(call);
        Long pinId = call.getLong("pinId");
        if (account == null || pinId == null) { call.reject("locked", "locked"); return; }
        String base = server;
        String token = call.getString("token");
        boolean discard = call.getBoolean("discard", false);
        folderCall(call, "remove failed", () -> folders().release(account, base, token, pinId, discard));
    }

    /** A new key for a folder whose key the server no longer accepts. */
    @PluginMethod
    public void resumeFolder(PluginCall call) {
        String account = openAccount(call);
        Long pinId = call.getLong("pinId");
        String token = call.getString("token");
        if (account == null || pinId == null || token == null) { call.reject("locked", "locked"); return; }
        String base = server;
        folderCall(call, "resume failed", () -> {
            folders().resume(account, base, token, pinId, deviceName().isEmpty() ? "Android" : deviceName());
            return null;
        });
    }

    /** The person's answer to a held pass: `upload`, `delete` or `restore`. */
    @PluginMethod
    public void settleFolder(PluginCall call) {
        String account = call.getString("account");
        Long pinId = call.getLong("pinId");
        String action = call.getString("action");
        if (account == null || pinId == null || action == null) { call.reject("missing folder"); return; }
        folderCall(call, "settle failed", () -> { folders().settle(account, pinId, action); return null; });
    }

    /** The signed-out accounts something of waits here for. */
    @PluginMethod
    public void leftBehind(PluginCall call) {
        folderCall(call, "unavailable", () -> folders().leftBehind());
    }

    /** Sign-out: every folder key of the account revoked where the server can, its copies deleted; with `keep`, not what only this phone has. */
    @PluginMethod
    public void forgetFolders(PluginCall call) {
        String account = call.getString("account");
        if (account == null) { call.reject("missing account"); return; }
        String token = call.getString("token");
        boolean keep = call.getBoolean("keep", false);
        folderCall(call, "forget failed", () -> folders().forget(account, token, keep));
    }

    /** The page locked the account: its folders leave the Files app. */
    @PluginMethod
    public void lockAccount(PluginCall call) {
        Open was = open;
        if (was != null && was.account().equals(call.getString("account"))) held = open = null;
        folders().getLock().closed(call.getString("account"));
        folders().rootsChanged();
        folderWork.execute(() -> folders().sweepLocked());
        call.resolve();
    }

    /** Asked when a folder is first kept (Android 13 and later ask the person). */
    @PluginMethod
    public void notificationPermission(PluginCall call) {
        if (Build.VERSION.SDK_INT < 33 || getPermissionState("notifications") == PermissionState.GRANTED) {
            notificationsAnswered(call);
            return;
        }
        requestPermissionForAlias("notifications", call, "notificationsAnswered");
    }

    @PermissionCallback
    private void notificationsAnswered(PluginCall call) {
        NotificationManager manager = getContext().getSystemService(NotificationManager.class);
        JSObject result = new JSObject();
        result.put("granted", manager != null && manager.areNotificationsEnabled());
        call.resolve(result);
    }

    // --- Uploads that go on with the app closed (transfer/UploadCenter) ------

    private UploadCenter uploads() { return UploadCenter.get(getContext()); }

    /**
     * Shared files (takeShared) to a server folder, in the background: they
     * leave the cache for the app's own storage and are the native side's from
     * then on. Rejects with nothing taken: `encrypted` (only the page can
     * write there), `place` (no folder to upload to), `forbidden`, ...
     */
    @PluginMethod
    public void uploadInBackground(PluginCall call) {
        Open now = openFor(call);
        String base = server;
        String path = call.getString("path");
        JSArray paths = call.getArray("files", new JSArray());
        if (now == null || path == null) { call.reject("locked", "locked"); return; }
        folderCall(call, "upload failed", () -> {
            String root = new File(getContext().getCacheDir(), SHARE_DIR).getCanonicalPath() + File.separator;
            List<File> files = new ArrayList<>();
            for (int i = 0; i < paths.length(); i++) {
                File file = new File(paths.getString(i)).getCanonicalFile();
                // Only our own cached copies, never a path the page made up.
                if (file.getPath().startsWith(root) && file.isFile()) files.add(file);
            }
            return uploads().take(now.account(), base, now.token(), path, files);
        });
    }

    /** The system's file picker, then the picked files go up in the background, read where they are. */
    @PluginMethod
    public void pickUploads(PluginCall call) {
        if (openFor(call) == null || call.getString("path") == null) { call.reject("locked", "locked"); return; }
        Intent pick = new Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*")
            .putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
        startActivityForResult(call, pick, "pickedUploads");
    }

    @ActivityCallback
    private void pickedUploads(PluginCall call, ActivityResult result) {
        if (call == null) return;
        Intent data = result.getData();
        Set<Uri> picked = new LinkedHashSet<>();
        if (result.getResultCode() == Activity.RESULT_OK && data != null) {
            if (data.getData() != null) picked.add(data.getData());
            ClipData clip = data.getClipData();
            for (int i = 0; clip != null && i < clip.getItemCount(); i++) {
                if (clip.getItemAt(i).getUri() != null) picked.add(clip.getItemAt(i).getUri());
            }
        }
        if (picked.isEmpty()) {
            JSObject none = new JSObject();
            none.put("started", 0);
            call.resolve(none);
            return;
        }
        Open now = openFor(call);
        String base = server;
        if (now == null) { call.reject("locked", "locked"); return; }
        folderCall(call, "upload failed", () ->
            uploads().pick(now.account(), base, now.token(), call.getString("path"), new ArrayList<>(picked)));
    }

    @PluginMethod
    public void cancelUploads(PluginCall call) {
        folderCall(call, "cancel failed", () -> { uploads().cancelAll(); return null; });
    }

    // --- Notifications while the app is closed (push/PushCenter) -------------

    private PushCenter push() { return PushCenter.get(getContext()); }

    @PluginMethod
    public void getPush(PluginCall call) {
        String account = call.getString("accountId");
        if (account == null) { call.reject("missing account"); return; }
        folderCall(call, "push unavailable", () -> push().state(account));
    }

    /**
     * Turning it on: does the server send there, may the app show
     * notifications, is there an app to carry them. What is missing is the
     * answer's `reason`, and the switch stays off.
     */
    @PluginMethod
    public void setPush(PluginCall call) {
        Open now = openFor(call);
        String base = server;
        if (now == null) { call.reject("locked", "locked"); return; }
        if (!call.getBoolean("enabled", false)) {
            folderCall(call, "push failed", () -> { push().turnOff(now.account(), base, now.token()); return push().state(now.account()); });
            return;
        }
        int since = folders().signOuts(now.account());
        folderWork.execute(() -> {
            try {
                String key = push().offer(base, now.token());
                boolean ask = Build.VERSION.SDK_INT >= 33 && getPermissionState("notifications") != PermissionState.GRANTED;
                String missing = key == null ? "server" : push().distributors().isEmpty() ? "no-distributor"
                    : !ask && !push().allowed() ? "permission" : null;
                if (missing != null) {
                    push().refused(now.account(), missing, since);
                    call.resolve(push().state(now.account()));
                    return;
                }
                // Asked only once the server and the phone can: a permission is not asked for nothing.
                if (ask) {
                    getActivity().runOnUiThread(() -> requestPermissionForAlias("notifications", call, "pushAllowed"));
                    return;
                }
                // Several to choose from: the system asks the person, once.
                getActivity().runOnUiThread(() -> UnifiedPush.tryUseCurrentOrDefaultDistributor(getActivity(), chosen -> {
                    folderCall(call, "push failed", () -> {
                        if (!chosen) push().refused(now.account(), "no-distributor", since);
                        else push().register(now.account(), base, now.token(), key, since);
                        return push().state(now.account());
                    });
                    return kotlin.Unit.INSTANCE;
                }));
            } catch (FolderSyncException e) {
                call.reject(e.getMessage(), e.getCode());
            } catch (Exception e) {
                call.reject("push failed");
            }
        });
    }

    @PermissionCallback
    private void pushAllowed(PluginCall call) {
        if (getPermissionState("notifications") == PermissionState.GRANTED) { setPush(call); return; }
        Open now = openFor(call);
        if (now == null) { call.reject("locked", "locked"); return; }
        int since = folders().signOuts(now.account());
        folderCall(call, "push failed", () -> { push().refused(now.account(), "permission", since); return push().state(now.account()); });
    }

    // --- The camera backup (backup/BackupCenter) ----------------------------

    private BackupCenter backups() { return BackupCenter.get(getContext()); }

    /** The open account, when it is the one the page names in `accountId`; null when it is not. */
    private Open openFor(PluginCall call) {
        Open now = open;
        String account = call.getString("accountId");
        if (now == null || !now.account().equals(account)) return null;
        try { offline.session(account); } catch (Exception e) { return null; }
        return now;
    }

    @PluginMethod
    public void getBackup(PluginCall call) {
        String account = call.getString("accountId");
        if (account == null) { call.reject("missing account"); return; }
        Open now = openFor(call);
        String base = server;
        folderCall(call, "backup unavailable", () -> {
            JSObject state = backups().state(account, base, now == null ? null : now.token());
            // Not waited for: a server that is away takes its time. The event says how it ended.
            if (now != null) backups().tryLeft(account, now.token());
            return state;
        });
    }

    /** Turning it on asks for the photos first; without them it stays as it was (code `permission`). */
    @PluginMethod
    public void setBackup(PluginCall call) {
        if (!BuildConfig.CAMERA_BACKUP) { call.reject("this build has no camera backup", "unsupported"); return; }
        if (openFor(call) == null) { call.reject("locked", "locked"); return; }
        boolean videos = call.getBoolean("includeVideos", false);
        // Asked when it is turned on or videos are added, not at every other change:
        // "only some photos" would bring Android's picker up each time.
        BackupSettings before = backups().settings(call.getString("accountId"));
        boolean same = before.getEnabled() && (before.getIncludeVideos() || !videos)
            && backups().getRoll().access() != CameraRoll.Access.NONE;
        if (call.getBoolean("enabled", false) && !same && !photosAsked(videos)) {
            requestPermissionForAlias(photoAlias(videos), call, "photosAnswered");
            return;
        }
        applyBackup(call);
    }

    private static String photoAlias(boolean videos) {
        if (Build.VERSION.SDK_INT >= 34) return videos ? "videos34" : "photos34";
        if (Build.VERSION.SDK_INT == 33) return videos ? "videos33" : "photos33";
        return Build.VERSION.SDK_INT >= 29 ? "photos29" : "photos26";
    }

    private boolean photosAsked(boolean videos) {
        if (backups().getRoll().access() != CameraRoll.Access.ALL) return false;
        return Build.VERSION.SDK_INT < 33 || !videos
            || getContext().checkSelfPermission(Manifest.permission.READ_MEDIA_VIDEO) == android.content.pm.PackageManager.PERMISSION_GRANTED;
    }

    @PermissionCallback
    private void photosAnswered(PluginCall call) {
        if (backups().getRoll().access() == CameraRoll.Access.NONE) { call.reject("photos not allowed", "permission"); return; }
        applyBackup(call);
    }

    private void applyBackup(PluginCall call) {
        Open now = openFor(call);
        if (now == null) { call.reject("locked", "locked"); return; }
        String base = server;
        BackupSettings wanted = new BackupSettings(call.getBoolean("enabled", false), call.getString("folder", ""),
            call.getBoolean("wifiOnly", true), call.getBoolean("chargingOnly", false), call.getBoolean("includeVideos", false));
        folderCall(call, "backup failed", () -> {
            backups().set(now.account(), base, now.token(), wanted);
            return backups().state(now.account(), base, now.token());
        });
    }

    @PluginMethod
    public void backupNow(PluginCall call) {
        String account = call.getString("accountId");
        if (account == null) { call.reject("missing account"); return; }
        folderCall(call, "backup failed", () -> {
            JSObject result = new JSObject();
            result.put("started", backups().now(account));
            return result;
        });
    }

    /** "Only on Wi-Fi": folder sync, uploads and the camera backup of every account on this phone. */
    @PluginMethod
    public void getSyncOptions(PluginCall call) {
        folderCall(call, "options unavailable", this::syncOptions);
    }

    @PluginMethod
    public void setSyncOptions(PluginCall call) {
        boolean wifi = call.getBoolean("wifiOnly", false);
        folderCall(call, "options failed", () -> { folders().setWifiOnly(wifi); return syncOptions(); });
    }

    /** The account's whole server in the Files app (sync/ServerFiles), or only its kept folders. */
    @PluginMethod
    public void getFilesApp(PluginCall call) {
        String account = call.getString("account");
        if (account == null) { call.reject("missing account"); return; }
        folderCall(call, "options unavailable", () -> folders().filesApp(account));
    }

    @PluginMethod
    public void setFilesApp(PluginCall call) {
        String account = call.getString("account");
        if (account == null) { call.reject("missing account"); return; }
        boolean on = call.getBoolean("enabled", false);
        folderCall(call, "options failed", () -> folders().setFilesApp(account, on));
    }

    /** What other apps saved through the Files app and the server does not have yet. */
    @PluginMethod
    public void waitingSaves(PluginCall call) {
        String account = call.getString("account");
        if (account == null) { call.reject("missing account"); return; }
        folderCall(call, "saves unavailable", () -> folders().waitingSaves(account));
    }

    /** Changes in the account's kept folders that the server does not have yet. */
    @PluginMethod
    public void unsentChanges(PluginCall call) {
        String account = call.getString("account");
        if (account == null) { call.reject("missing account"); return; }
        folderCall(call, "changes unavailable", () -> folders().unsentChanges(account));
    }

    @PluginMethod
    public void retrySaves(PluginCall call) {
        folderCall(call, "retry failed", () -> { folders().getFiles().resume(true); return null; });
    }

    @PluginMethod
    public void dropSave(PluginCall call) {
        String account = call.getString("account");
        String id = call.getString("id");
        if (openAccount(call) == null || id == null) { call.reject("locked"); return; }
        folderCall(call, "delete failed", () -> { folders().dropSave(account, id); return null; });
    }

    /** A waiting save to where the person wants it, through the system's save dialog. It goes on waiting. */
    @PluginMethod
    public void exportSave(PluginCall call) {
        String name = call.getString("name", "");
        if (openAccount(call) == null || call.getString("id") == null) { call.reject("locked"); return; }
        Intent pick = new Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
            .setType(mimeOf(name)).putExtra(Intent.EXTRA_TITLE, name);
        startActivityForResult(call, pick, "pickedForSave");
    }

    @ActivityCallback
    private void pickedForSave(PluginCall call, ActivityResult result) {
        if (call == null) return;
        Uri target = result.getResultCode() == Activity.RESULT_OK && result.getData() != null ? result.getData().getData() : null;
        if (target == null) { call.resolve(new JSObject().put("saved", false)); return; }
        folderCall(call, "save failed", () -> {
            File from = openAccount(call) == null ? null : folders().waitingSave(call.getString("account"), call.getString("id"));
            if (from == null) throw new IOException("gone");
            try (InputStream in = new java.io.FileInputStream(from);
                 OutputStream out = getContext().getContentResolver().openOutputStream(target, "wt")) {
                if (out == null) throw new IOException("no stream");
                byte[] buf = new byte[1 << 16];
                for (int r; (r = in.read(buf)) > 0; ) out.write(buf, 0, r);
            }
            return new JSObject().put("saved", true);
        });
    }

    private JSObject syncOptions() {
        JSObject options = new JSObject();
        options.put("wifiOnly", BackgroundOptions.INSTANCE.wifiOnly(getContext()));
        return options;
    }

    /** The app's own relock (src/main.ts RELOCK_AFTER_MS) also takes a locked account's folders out of the Files app. */
    private final Runnable relock = () -> {
        folders().rootsChanged();
        folderWork.execute(() -> folders().sweepLocked());
    };

    @Override protected void handleOnPause() {
        folders().getLock().background();
        uploads().setVisible(false);
        main.removeCallbacks(relock);
        main.postDelayed(relock, LockState.RELOCK_AFTER_MS);
        super.handleOnPause();
    }

    @Override protected void handleOnResume() {
        main.removeCallbacks(relock);
        folders().getLock().foreground();
        uploads().setVisible(true);
        // What a restart of the phone or a stopped app left behind goes on.
        folderWork.execute(() -> {
            if (LocalNetwork.INSTANCE.regained(getContext())) folders().goOn();
            uploads().resume();
            folders().getFiles().resume(true);
            folders().sweepLocked();
        });
        folders().rootsChanged();
        super.handleOnResume();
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
        backups().setListener(null);
        uploads().setListener(null);
        held = open = null;
        invalidate();
        offline.activate(null);
        downloads.shutdownNow();
        for (Target target : targets.values()) {
            try { target.out().close(); } catch (IOException ignored) { /* going away */ }
        }
        targets.clear();
        saves.shutdownNow();
        folderWork.shutdown();
        main.removeCallbacks(relock);
        super.handleOnDestroy();
    }
}
