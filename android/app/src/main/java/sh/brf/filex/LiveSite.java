package sh.brf.filex;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.Dialog;
import android.view.ViewGroup;
import android.view.Window;
import android.webkit.*;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;
import androidx.webkit.ProfileStore;
import androidx.webkit.WebViewCompat;
import androidx.webkit.WebViewFeature;
import java.net.URI;
import java.util.UUID;

/** A plain browser dialog, never the activity's Capacitor WebView. */
final class LiveSite {
    /** How a visit ended: whether the site was shown, and whether its renderer stopped. Called once. */
    interface Outcome { void done(boolean shown, boolean stopped); }

    private static final String PREFIX = "filex-live-";
    private final Activity host;
    private final Outcome complete;
    private final String profile = PREFIX + UUID.randomUUID();
    private WebView page;
    private Dialog dialog;
    private TextView address;
    private boolean finished, loaded, stopped;

    LiveSite(Activity host, Outcome complete) {
        this.host = host;
        this.complete = complete;
    }

    /**
     * The chosen origin only: https, or plain http on this device (the same rule
     * as live.ts). The app's own origin (https://localhost) is never a server.
     */
    static boolean allows(URI entry, String raw) {
        try {
            URI url = URI.create(raw);
            String host = url.getHost();
            if (host == null || url.getUserInfo() != null || !host.equalsIgnoreCase(entry.getHost())
                    || url.getPort() != entry.getPort() || url.getScheme() == null
                    || !url.getScheme().equals(entry.getScheme())) {
                return false;
            }
            if ("https".equals(url.getScheme())) return !"localhost".equalsIgnoreCase(host);
            return "http".equals(url.getScheme()) && loopback(host);
        } catch (RuntimeException invalid) { return false; }
    }

    /** This device: localhost, 127.0.0.0/8, ::1. */
    static boolean loopback(String host) {
        String h = host.toLowerCase(java.util.Locale.ROOT);
        return "localhost".equals(h) || "[::1]".equals(h) || "::1".equals(h)
            || h.matches("127\\.\\d{1,3}\\.\\d{1,3}\\.\\d{1,3}");
    }

    void open(String raw) {
        try {
            URI entry = URI.create(raw);
            if (!allows(entry, raw) || entry.getRawQuery() != null || entry.getRawFragment() != null
                    || !entry.getRawPath().endsWith("/drive/") || host.isFinishing()
                    || !WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)) {
                dispose();
                return;
            }
            page = new WebView(host);
            if (!isolate(page)) {
                dispose();
                return;
            }
            WebSettings settings = page.getSettings();
            settings.setAllowFileAccess(false);
            settings.setAllowContentAccess(false);
            settings.setGeolocationEnabled(false);
            settings.setMixedContentMode(WebSettings.MIXED_CONTENT_NEVER_ALLOW);
            settings.setCacheMode(WebSettings.LOAD_NO_CACHE);
            settings.setDomStorageEnabled(true);
            settings.setJavaScriptEnabled(true);
            dialog = new Dialog(host, android.R.style.Theme_DeviceDefault_NoActionBar);
            dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
            LinearLayout layout = new LinearLayout(host);
            layout.setOrientation(LinearLayout.VERTICAL);
            layout.setOnApplyWindowInsetsListener((view, insets) -> {
                view.setPadding(insets.getSystemWindowInsetLeft(), insets.getSystemWindowInsetTop(),
                    insets.getSystemWindowInsetRight(), insets.getSystemWindowInsetBottom());
                return insets;
            });
            address = new TextView(host);
            address.setText(entry.getAuthority());
            LinearLayout bar = new LinearLayout(host);
            bar.addView(address, new LinearLayout.LayoutParams(0, -2, 1));
            Button refresh = new Button(host);
            refresh.setText(R.string.live_refresh);
            refresh.setOnClickListener(v -> confirm(() -> page.loadUrl(raw)));
            bar.addView(refresh);
            Button close = new Button(host);
            close.setText(R.string.live_close);
            close.setOnClickListener(v -> confirm(this::dispose));
            bar.addView(close);
            layout.addView(bar);
            layout.addView(page, new LinearLayout.LayoutParams(-1, 0, 1));
            page.setWebViewClient(guard(entry));
            dialog.setContentView(layout);
            dialog.setCancelable(false);
            dialog.setOnKeyListener((d, key, event) -> {
                if (key != android.view.KeyEvent.KEYCODE_BACK) return false;
                if (event.getAction() == android.view.KeyEvent.ACTION_UP) confirm(this::dispose);
                return true;
            });
            dialog.show();
            page.loadUrl(raw);
        } catch (RuntimeException unavailable) { dispose(); }
    }

    /** A fresh profile for this visit; stale ones left by an earlier process are reclaimed first. */
    private boolean isolate(WebView view) {
        if (WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)) {
            ProfileStore store = ProfileStore.getInstance();
            // Never touch the default store.
            for (String name : store.getAllProfileNames()) {
                if (name.startsWith(PREFIX)) discard(name);
            }
            WebViewCompat.setProfile(view, profile);
            return true;
        }
        return false;
    }

    Guard guard(URI entry) { return new Guard(entry, this); }

    /** Keeps the page on the chosen origin and tells the visit what happened to it. */
    static final class Guard extends WebViewClient {
        private final URI entry;
        private final LiveSite site;

        Guard(URI entry, LiveSite site) {
            this.entry = entry;
            this.site = site;
        }

        @Override public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
            return !allows(entry, request.getUrl().toString());
        }
        @Override public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
            if (request.isForMainFrame() && !allows(entry, request.getUrl().toString())) {
                return new WebResourceResponse("text/plain", "utf-8", null);
            }
            return null;
        }
        @Override public void onPageCommitVisible(WebView view, String url) {
            if (allows(entry, url)) site.loaded = true;
        }
        @Override public void onReceivedError(WebView view, WebResourceRequest request, WebResourceError error) {
            if (request.isForMainFrame()) site.failed();
        }
        @Override public void onReceivedHttpError(WebView view, WebResourceRequest request, WebResourceResponse error) {
            if (request.isForMainFrame()) site.failed();
        }
        /**
         * The renderer crashed or the system killed it for memory. Returning
         * true keeps the app alive; this WebView cannot be used again, so the
         * visit ends and the person is sent to the backup explorer. Crash or
         * kill ends the same way, so the detail is not read.
         */
        @Override public boolean onRenderProcessGone(WebView view, RenderProcessGoneDetail detail) {
            site.renderGone();
            return true;
        }
    }

    private void failed() {
        if (!loaded) dispose();
        else address.setText(R.string.live_error);
    }

    /** The page's renderer is gone: close the dialog, destroy the dead WebView, report a stop. */
    void renderGone() {
        if (finished) return;
        stopped = true;
        dispose();
    }

    private void confirm(Runnable action) {
        new AlertDialog.Builder(host).setMessage(R.string.live_confirm)
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(android.R.string.ok, (d, which) -> { if (!finished) action.run(); }).show();
    }

    private static void discard(String name) {
        try {
            if (WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)) ProfileStore.getInstance().deleteProfile(name);
        } catch (IllegalStateException busy) { /* Retry on next open; names are never reused. */ }
    }

    void dispose() {
        if (finished) return;
        finished = true;
        if (dialog != null) dialog.dismiss();
        if (page != null) {
            if (page.getParent() instanceof ViewGroup parent) parent.removeView(page);
            page.destroy();
            discard(profile);
        }
        complete.done(loaded && !stopped, stopped);
    }
}
