package com.qingchat.app;

import android.app.Activity;
import android.app.Dialog;
import android.graphics.Color;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.View;
import android.view.Window;
import android.view.WindowManager;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;
import java.util.Locale;
import java.util.function.Consumer;

/** The authorization WebView never exports cookies or injects scripts. */
final class LoginWindow {
    private final Activity host;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Runnable cancel;
    private final Consumer<String> failure;
    private final Dialog dialog;
    private final TextView origin;
    private final ProgressBar spinner;
    private WebView browser;
    private boolean closed;
    private int callbackPort;

    LoginWindow(Activity host, Runnable cancel, Consumer<String> failure) {
        this.host = host;
        this.cancel = cancel;
        this.failure = failure;
        dialog = new Dialog(host, android.R.style.Theme_Material_Light_NoActionBar);
        dialog.setCanceledOnTouchOutside(false);
        dialog.setOnCancelListener(d -> { if (!closed) cancel.run(); });
        Window w = dialog.getWindow();
        w.addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        w.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
        LinearLayout page = Ui.column(host);
        page.setFitsSystemWindows(true);
        page.setBackgroundColor(Color.WHITE);
        LinearLayout header = Ui.row(host);
        header.setPadding(dp(16), 0, dp(6), 0);
        origin = Ui.text(host, "正在打开登录页…", 14, Ui.TEXT, true);
        origin.setSingleLine(true);
        origin.setEllipsize(android.text.TextUtils.TruncateAt.END);
        header.addView(origin, Ui.lp(0, -2, 1));
        TextView close = Ui.text(host, "取消", 15, Ui.ACCENT, true);
        close.setGravity(Gravity.CENTER);
        close.setOnClickListener(v -> cancel.run());
        header.addView(close, Ui.lp(dp(58), dp(48)));
        page.addView(header, Ui.matchWidth());
        spinner = new ProgressBar(host, null, android.R.attr.progressBarStyleHorizontal);
        spinner.setIndeterminate(true);
        page.addView(spinner, Ui.lp(-1, dp(3)));
        browser = new WebView(host);
        browser.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_AUTO);
        WebSettings settings = browser.getSettings();
        settings.setJavaScriptEnabled(true);
        settings.setDomStorageEnabled(true);
        settings.setAllowContentAccess(false);
        settings.setAllowFileAccess(false);
        settings.setMixedContentMode(WebSettings.MIXED_CONTENT_NEVER_ALLOW);
        settings.setJavaScriptCanOpenWindowsAutomatically(false);
        settings.setCacheMode(WebSettings.LOAD_NO_CACHE);
        browser.setWebViewClient(new Client());
        page.addView(browser, Ui.lp(-1, 0, 1));
        dialog.setContentView(page);
    }
    private int dp(int d) { return Ui.dp(host, d); }

    void show(AuthManager.AuthAttempt attempt) {
        Uri start = Uri.parse(attempt.url);
        if (!"https".equals(start.getScheme()) || !"auth.openai.com".equals(start.getHost())
                || !"/api/accounts/authorize".equals(start.getPath()) || start.getUserInfo() != null) {
            fail("授权入口无效，已停止登录。"); return;
        }
        callbackPort = attempt.server.getPort();
        dialog.show();
        origin.setText("auth.openai.com");
        browser.loadUrl(attempt.url);
    }

    private boolean allowedTop(Uri u) {
        if (u == null || u.getUserInfo() != null || u.getHost() == null) return false;
        if ("http".equals(u.getScheme())) {
            return "127.0.0.1".equals(u.getHost()) && u.getPort() == callbackPort &&
                    OAuthPkce.REDIRECT_PATH.equals(u.getEncodedPath());
        }
        if (!"https".equals(u.getScheme()) || (u.getPort() != -1 && u.getPort() != 443)) return false;
        return officialHost(u.getHost().toLowerCase(Locale.ROOT));
    }

    static boolean officialHost(String domain) {
        return domain.equals("auth.openai.com") ||
                domain.equals("auth0.openai.com") || domain.equals("chatgpt.com") ||
                domain.equals("auth.chatgpt.com") || domain.equals("www.chatgpt.com") ||
                domain.equals("accounts.google.com") || domain.equals("accounts.youtube.com") ||
                domain.equals("www.google.com") || domain.equals("appleid.apple.com") ||
                domain.equals("idmsa.apple.com") || domain.equals("account.apple.com") ||
                domain.equals("login.live.com") || domain.equals("login.microsoftonline.com") ||
                domain.equals("challenges.cloudflare.com");
    }

    private final class Client extends WebViewClient {
        @Override public boolean shouldOverrideUrlLoading(WebView v, WebResourceRequest request) {
            if (!request.isForMainFrame()) return false;
            if (allowedTop(request.getUrl())) return false;
            Uri destination = request.getUrl();
            boolean web = "https".equals(destination.getScheme());
            android.widget.Toast.makeText(host, web ? "此地址不在登录范围内，请选择其他登录方式"
                    : "已阻止跳转到外部应用，可继续使用当前登录页", android.widget.Toast.LENGTH_LONG).show();
            return true;
        }
        @Override public void onPageStarted(WebView v, String url, android.graphics.Bitmap icon) {
            if (closed) return;
            Uri u = Uri.parse(url);
            if (!allowedTop(u)) { v.stopLoading(); fail("非登录页面已被拦截。"); return; }
            origin.setText("127.0.0.1".equals(u.getHost()) ? "正在确认授权…" : u.getHost());
            spinner.setVisibility(View.VISIBLE);
        }
        @Override public void onPageFinished(WebView v, String url) {
            if (!closed) spinner.setVisibility(View.INVISIBLE);
        }
        @Override public void onReceivedError(WebView v, WebResourceRequest req, WebResourceError err) {
            if (closed || !req.isForMainFrame()) return;
            String suffix = "（" + err.getErrorCode() + "）";
            if ("127.0.0.1".equals(req.getUrl().getHost())) {
                fail("未能完成本机授权回调" + suffix); return;
            }
            fail("登录页连接失败" + suffix + "。请检查网络，原账号仍保留。");
        }
        @Override public void onReceivedHttpError(WebView v, WebResourceRequest req, WebResourceResponse response) {
            if (!closed && req.isForMainFrame()) {
                origin.setText("登录页 · HTTP " + response.getStatusCode());
            }
        }
        @Override public boolean onRenderProcessGone(WebView v, android.webkit.RenderProcessGoneDetail details) {
            fail("登录窗口已关闭，原账号仍保留。请重试。");
            return true;
        }
    }

    private void fail(String reason) {
        handler.post(() -> { if (!closed && !host.isDestroyed()) failure.accept(reason); });
    }
    void close() {
        if (closed) return;
        closed = true;
        if (dialog.isShowing()) dialog.dismiss();
        WebView old = browser;
        browser = null;
        if (old != null) {
            old.stopLoading();
            if (old.getParent() instanceof android.view.ViewGroup) ((android.view.ViewGroup)old.getParent()).removeView(old);
            old.destroy();
        }
    }
}
