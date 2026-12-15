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
import java.util.function.Consumer;

/** A plain browser dialog, never the activity's Capacitor WebView. */
final class LiveSite {
    private static final String PREFIX = "filex-live-";
    private final Activity host;
    private final Consumer<Boolean> complete;
    private final String profile = PREFIX + UUID.randomUUID();
    private WebView page;
    private Dialog dialog;
    private boolean finished, loaded;

    LiveSite(Activity host, Consumer<Boolean> complete) {
        this.host = host;
        this.complete = complete;
    }

    static boolean allows(URI entry, String raw) {
        try {
            URI url = URI.create(raw);
            return "https".equals(url.getScheme()) && url.getHost() != null && url.getUserInfo() == null
                && !"localhost".equalsIgnoreCase(url.getHost()) && url.getHost().equalsIgnoreCase(entry.getHost())
                && url.getPort() == entry.getPort();
        } catch (RuntimeException invalid) { return false; }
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
            // Reclaim stale profiles after process death. Never touch the default store.
            ProfileStore store = ProfileStore.getInstance();
            for (String name : store.getAllProfileNames()) {
                if (name.startsWith(PREFIX)) discard(name);
            }
            page = new WebView(host);
            WebViewCompat.setProfile(page, profile);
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
            TextView address = new TextView(host);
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
            page.setWebViewClient(new WebViewClient() {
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
                    if (allows(entry, url)) loaded = true;
                }
                @Override public void onReceivedError(WebView view, WebResourceRequest request, WebResourceError error) {
                    if (request.isForMainFrame()) failed();
                }
                @Override public void onReceivedHttpError(WebView view, WebResourceRequest request, WebResourceResponse error) {
                    if (request.isForMainFrame()) failed();
                }
                private void failed() {
                    if (!loaded) dispose();
                    else address.setText(R.string.live_error);
                }
            });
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
        complete.accept(loaded);
    }
}
