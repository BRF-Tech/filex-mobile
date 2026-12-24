package sh.brf.filex;

import android.app.Activity;
import android.app.Dialog;
import android.content.res.ColorStateList;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.webkit.*;
import android.widget.ImageButton;
import android.widget.LinearLayout;
import android.widget.TextView;
import androidx.appcompat.app.AlertDialog;
import androidx.core.view.WindowCompat;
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
    private TextView note;
    private boolean finished, loaded, stopped;

    LiveSite(Activity host, Outcome complete) {
        this.host = host;
        this.complete = complete;
    }

    /**
     * The chosen origin only, over its own scheme: https, or http when the
     * address says so (the same rule as live.ts). The app's own origin
     * (https://localhost) is never a server.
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
            return "http".equals(url.getScheme());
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
            layout.setBackgroundColor(host.getColor(R.color.fx_bar));
            layout.setOnApplyWindowInsetsListener((view, insets) -> {
                view.setPadding(insets.getSystemWindowInsetLeft(), insets.getSystemWindowInsetTop(),
                    insets.getSystemWindowInsetRight(), insets.getSystemWindowInsetBottom());
                return insets;
            });
            layout.addView(bar(entry, raw), new LinearLayout.LayoutParams(-1, dp(56)));
            View line = new View(host);
            line.setBackgroundColor(host.getColor(R.color.fx_border));
            layout.addView(line, new LinearLayout.LayoutParams(-1, dp(1)));
            page.setBackgroundColor(host.getColor(R.color.fx_page));
            layout.addView(page, new LinearLayout.LayoutParams(-1, 0, 1));
            page.setWebViewClient(guard(entry));
            dialog.setContentView(layout);
            dialog.setCancelable(false);
            dialog.setOnKeyListener((d, key, event) -> {
                if (key != android.view.KeyEvent.KEYCODE_BACK) return false;
                if (event.getAction() == android.view.KeyEvent.ACTION_UP) confirm(R.string.live_confirm, R.string.live_close, this::dispose);
                return true;
            });
            dialog.show();
            Window window = dialog.getWindow();
            if (window != null) {
                window.setBackgroundDrawable(new ColorDrawable(host.getColor(R.color.fx_bar)));
                boolean dark = host.getResources().getBoolean(R.bool.fx_dark);
                var bars = WindowCompat.getInsetsController(window, window.getDecorView());
                bars.setAppearanceLightStatusBars(!dark);
                bars.setAppearanceLightNavigationBars(!dark);
            }
            page.loadUrl(raw);
        } catch (RuntimeException unavailable) { dispose(); }
    }

    /**
     * The bar over the server's page, in the explorer's look (res/values
     * colors are its tokens): the server, a warning under it when the
     * connection is not encrypted, then refresh and close as icons.
     */
    private LinearLayout bar(URI entry, String raw) {
        LinearLayout bar = new LinearLayout(host);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setPadding(dp(16), 0, dp(4), 0);
        LinearLayout lines = new LinearLayout(host);
        lines.setOrientation(LinearLayout.VERTICAL);
        TextView address = new TextView(host);
        address.setText(entry.getAuthority());
        address.setTextColor(host.getColor(R.color.fx_text));
        address.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        address.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        address.setSingleLine(true);
        address.setEllipsize(TextUtils.TruncateAt.MIDDLE);
        lines.addView(address);
        note = new TextView(host);
        note.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
        note.setMaxLines(2);
        note.setEllipsize(TextUtils.TruncateAt.END);
        boolean insecure = "http".equals(entry.getScheme());
        note.setText(insecure ? Words.text(host, R.string.live_insecure) : "");
        note.setTextColor(host.getColor(R.color.fx_warning_ink));
        note.setVisibility(insecure ? View.VISIBLE : View.GONE);
        lines.addView(note);
        bar.addView(lines, new LinearLayout.LayoutParams(0, -2, 1));
        bar.addView(iconButton(R.drawable.ic_live_refresh, R.string.live_refresh,
            v -> confirm(R.string.live_confirm_refresh, R.string.live_refresh, () -> page.loadUrl(raw))));
        bar.addView(iconButton(R.drawable.ic_live_close, R.string.live_close,
            v -> confirm(R.string.live_confirm, R.string.live_close, this::dispose)));
        return bar;
    }

    /** A 48dp icon button with its name for TalkBack and a long press. */
    private ImageButton iconButton(int drawable, int label, View.OnClickListener click) {
        ImageButton button = new ImageButton(host);
        button.setImageResource(drawable);
        button.setImageTintList(ColorStateList.valueOf(host.getColor(R.color.fx_text_muted)));
        button.setContentDescription(Words.text(host, label));
        button.setTooltipText(Words.text(host, label));
        TypedValue ripple = new TypedValue();
        host.getTheme().resolveAttribute(android.R.attr.selectableItemBackgroundBorderless, ripple, true);
        button.setBackgroundResource(ripple.resourceId);
        button.setOnClickListener(click);
        button.setLayoutParams(new LinearLayout.LayoutParams(dp(48), dp(48)));
        return button;
    }

    private int dp(float value) {
        return Math.round(value * host.getResources().getDisplayMetrics().density);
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
        else {
            note.setText(Words.text(host, R.string.live_error));
            note.setTextColor(host.getColor(R.color.fx_danger));
            note.setVisibility(View.VISIBLE);
        }
    }

    /** The page's renderer is gone: close the dialog, destroy the dead WebView, report a stop. */
    void renderGone() {
        if (finished) return;
        stopped = true;
        dispose();
    }

    /** A question before the page goes: the answer names what happens ("Close"), the other keeps the page. */
    private void confirm(int message, int yes, Runnable action) {
        AlertDialog question = new AlertDialog.Builder(host).setMessage(Words.text(host, message))
            .setNegativeButton(Words.text(host, R.string.live_stay), null)
            .setPositiveButton(Words.text(host, yes), (d, which) -> { if (!finished) action.run(); }).show();
        // Written as the app writes its buttons ("Kapat"), not in capitals.
        for (int which : new int[]{ AlertDialog.BUTTON_POSITIVE, AlertDialog.BUTTON_NEGATIVE }) {
            android.widget.Button button = question.getButton(which);
            if (button != null) button.setAllCaps(false);
        }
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
