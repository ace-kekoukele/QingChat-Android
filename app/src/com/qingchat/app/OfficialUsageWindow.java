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
import java.util.concurrent.Executor;

/** Dedicated official site window. WebView owns its login and never receives the app's API token. */
final class OfficialUsageWindow {
    interface Callback {
        void state(String message);
        void usage(WebUsage data);
        void closed();
    }
    private final Activity host;
    private final Callback callback;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final Dialog dialog;
    private final TextView label, reload, detail;
    private final ProgressBar progress;
    private WebView page;
    private boolean closed, ready, blocked;
    private boolean signInPage;
    private final boolean quick;
    private String reader;
    private int generation;
    private final Runnable readTimeout = () -> unavailable("未读到官网周限，请打开官方用量核对登录状态。");
    private final Runnable setupTimeout = () -> unavailable("用量页尚未就绪，请稍后重试");
    private final Runnable expire = () -> unavailable("本次查看已超时，请关闭后重试");

    boolean isQuick() { return quick; }
    OfficialUsageWindow(Activity activity, boolean quick, Callback callback) {
        this.quick=quick;
        this.host = activity;
        this.callback = callback;
        dialog = new Dialog(activity, android.R.style.Theme_Material_Light_NoActionBar);
        dialog.setCanceledOnTouchOutside(false);
        dialog.setOnCancelListener(d -> close());
        Window w = dialog.getWindow();
        w.addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        w.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
        LinearLayout body = Ui.column(activity);
        body.setFitsSystemWindows(true);
        body.setBackgroundColor(Color.WHITE);
        LinearLayout row = Ui.row(activity);
        row.setPadding(dp(16),0,dp(6),0);
        label = Ui.text(activity,"ChatGPT 用量",16,Ui.TEXT,true);
        row.addView(label,Ui.lp(0,-2,1));
        reload = Ui.text(activity,"用量页",15,Ui.ACCENT,true);
        reload.setGravity(Gravity.CENTER);
        reload.setEnabled(false);
        reload.setOnClickListener(v -> fetch());
        row.addView(reload,Ui.lp(dp(56),dp(48)));
        TextView exit = Ui.text(activity,"关闭",15,Ui.ACCENT,true);
        exit.setGravity(Gravity.CENTER);
        exit.setOnClickListener(v -> close());
        row.addView(exit,Ui.lp(dp(56),dp(48)));
        body.addView(row,Ui.matchWidth());
        detail = Ui.text(activity,"正在打开官方用量页…",13,Ui.TEXT_SECONDARY,false);
        detail.setPadding(dp(16),dp(4),dp(16),dp(10));
        body.addView(detail,Ui.matchWidth());
        progress = new ProgressBar(activity,null,android.R.attr.progressBarStyleHorizontal);
        progress.setIndeterminate(true);
        body.addView(progress,Ui.lp(-1,dp(3)));
        page = new WebView(activity);
        WebSettings s = page.getSettings();
        s.setAllowFileAccess(false);
        s.setAllowContentAccess(false);
        s.setJavaScriptCanOpenWindowsAutomatically(false);
        s.setMixedContentMode(WebSettings.MIXED_CONTENT_NEVER_ALLOW);
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setCacheMode(WebSettings.LOAD_NO_CACHE);
        page.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS);
        page.setWebViewClient(new Client());
        if (!quick) {
            body.addView(page,Ui.lp(-1,0,1));
            dialog.setContentView(body);
        } else {
            // A foreground-only refresh uses the same profile without opening a second UI.
            page.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
            page.setFocusable(false);
            page.setClickable(false);
            page.setAlpha(0f);
            android.widget.FrameLayout root=activity.findViewById(android.R.id.content);
            root.addView(page,0,new android.widget.FrameLayout.LayoutParams(-1,-1));
        }
    }
    private int dp(int n) { return Ui.dp(host,n); }

    void show(Executor io) {
        if (!quick) dialog.show();
        ui.postDelayed(setupTimeout,12000L);
        io.execute(() -> {
            try {
                StringBuilder js = new StringBuilder();
                try (java.io.BufferedReader input = new java.io.BufferedReader(new java.io.InputStreamReader(
                        host.getAssets().open("weekly-usage.js"), java.nio.charset.StandardCharsets.UTF_8))) {
                    for (String line; (line = input.readLine()) != null;) js.append(line).append('\n');
                }
                reader=js.toString();
                ui.post(() -> {
                    if (closed || blocked || page == null || host.isDestroyed()) return;
                    ui.removeCallbacks(setupTimeout);
                    ready = true;
                    reload.setEnabled(true);
                    ui.postDelayed(expire, OAuthPkce.AUTH_TTL_MS);
                    fetch();
                });
            } catch (java.io.IOException e) {
                ui.post(() -> unavailable("无法加载用量页读取脚本"));
            }
        });
    }
    private void fetch() {
        if (!ready || closed || page == null || blocked) return;
        signInPage = false;
        generation++;
        ui.removeCallbacks(readTimeout);
        if (quick) ui.postDelayed(readTimeout, 14500L);
        progress.setVisibility(View.VISIBLE);
        detail.setText("chatgpt.com · 正在读取官方设置");
        page.stopLoading();
        page.setVisibility(View.VISIBLE);
        page.loadUrl(OAuthPkce.USAGE_URL);
    }
    private static boolean trustedPage(Uri uri) {
        if (uri == null || !"https".equals(uri.getScheme()) || uri.getUserInfo()!=null
                || (uri.getPort()!=-1 && uri.getPort()!=443) || uri.getHost()==null) return false;
        String domain = uri.getHost().toLowerCase(java.util.Locale.ROOT);
        return LoginWindow.officialHost(domain);
    }

    private void showOrigin(Uri uri) {
        String domain = uri.getHost().toLowerCase(java.util.Locale.ROOT);
        String path = uri.getPath();
        boolean atUsage = domain.equals("chatgpt.com") && ("/settings/usage".equals(path)
                || "/settings/usage/".equals(path) || "settings/Usage".equalsIgnoreCase(uri.getFragment()));
        if (!domain.equals("chatgpt.com") || (path != null && path.startsWith("/auth/"))) signInPage = true;
        if (atUsage) signInPage = false;
        reload.setText(atUsage ? "刷新" : "用量页");
        label.setText(signInPage ? "网页登录" : "ChatGPT 用量");
        detail.setText(domain + " · " + (atUsage ? "请核对当前账号" : "登录后点右上角「用量页」"));
    }

    private boolean atUsagePage(int request) {
        if (request!=generation || closed || blocked || page==null || page.getUrl()==null) return false;
        Uri u=Uri.parse(page.getUrl());
        return trustedPage(u) && "chatgpt.com".equals(u.getHost()) &&
                ("/settings/usage".equals(u.getPath()) || "/settings/usage/".equals(u.getPath())
                 || "settings/usage".equalsIgnoreCase(u.getFragment()));
    }

    private void readPage(int request,int remaining) {
        if (!atUsagePage(request)) return;
        page.evaluateJavascript(reader, value -> {
            if (!atUsagePage(request)) return;
            WebUsage data=WebUsage.fromPage(value,System.currentTimeMillis());
            if (data==null) {
                if (remaining>0) ui.postDelayed(() -> readPage(request,remaining-1),650L);
                else if (!quick) detail.setText("chatgpt.com · 请确认已登录并打开套餐限额，再点刷新。");
                return;
            }
            ui.removeCallbacks(readTimeout);
            callback.usage(data);
            detail.setText("chatgpt.com · 已用 "+data.quota.consumed()+"，剩余 "+data.quota.remaining()
                    + "\n重置  " + data.resetLabel());
            if(quick) close();
        });
    }
    private void unavailable(String message) {
        if (closed || blocked) return;
        blocked = true;
        ui.removeCallbacks(setupTimeout);
        ui.removeCallbacks(expire);
        if (page != null) { page.stopLoading(); page.setVisibility(View.GONE); }
        progress.setVisibility(View.INVISIBLE);
        reload.setEnabled(false);
        detail.setText(message);
        callback.state(message);
        if (quick) close();
    }
    // Authentication is performed by the official website. The app never inspects input fields.
    private final class Client extends WebViewClient {
        @Override public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest req) {
            if (blocked || closed) return true;
            if (!req.isForMainFrame()) return false;
            if (quick && !"chatgpt.com".equals(req.getUrl().getHost())) {
                ui.post(() -> unavailable("官方用量页需要登录，请打开官方用量。"));
                return true;
            }
            if (trustedPage(req.getUrl())) return false;
            detail.setText("已阻止离开登录与用量页面，请在当前窗口继续。");
            return true;
        }
        @Override public void onPageStarted(WebView view,String url,android.graphics.Bitmap icon) {
            if (closed || blocked) return;
            generation++;
            Uri destination = Uri.parse(url);
            if (!trustedPage(destination)) { unavailable("已拦截非官方页面。"); return; }
            showOrigin(destination);
            progress.setVisibility(View.VISIBLE);
        }
        @Override public void onPageFinished(WebView view,String url) {
            if (closed || blocked || !trustedPage(Uri.parse(url))) return;
            progress.setVisibility(View.INVISIBLE);
            showOrigin(Uri.parse(url));
            int request=++generation;
            ui.postDelayed(() -> readPage(request,18),550L);
        }
        @Override public void onReceivedError(WebView view,WebResourceRequest req, WebResourceError err) {
            if (closed || blocked || !req.isForMainFrame()) return;
            progress.setVisibility(View.INVISIBLE);
            detail.setText("用量页连接失败（" + err.getErrorCode() + "），请点击刷新");
            callback.state("官方用量页连接失败，未获得新数据");
            if (quick) close();
        }
        @Override public void onReceivedHttpError(WebView view,WebResourceRequest req,WebResourceResponse response) {
            if (closed || blocked || !req.isForMainFrame()) return;
            if (response.getStatusCode()==401) {
                callback.state("官方用量页需要单独登录，请使用与 App 相同的账号。");
                detail.setText("请在官方网页完成登录，再打开用量页。");
                if (quick) ui.post(OfficialUsageWindow.this::close);
            }
        }
        @Override public boolean onRenderProcessGone(WebView view,android.webkit.RenderProcessGoneDetail d) {
            page = null;
            unavailable("用量窗口已关闭，请重试");
            return true;
        }
    }
    void close() {
        if (closed) return;
        closed=true;
        ui.removeCallbacksAndMessages(null);
        if (dialog.isShowing()) dialog.dismiss();
        WebView old = page;
        page=null;
        if (old!=null) {
            old.stopLoading();
            if (old.getParent() instanceof android.view.ViewGroup) ((android.view.ViewGroup)old.getParent()).removeView(old);
            old.destroy();
        }
        callback.closed();
    }
}
