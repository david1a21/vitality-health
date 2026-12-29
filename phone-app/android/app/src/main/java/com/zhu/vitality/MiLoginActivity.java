package com.zhu.vitality;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.graphics.Color;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.webkit.CookieManager;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;

import java.lang.ref.WeakReference;

/**
 * 内置小米账号登录页：避免跳到外部浏览器后切回被杀、或误扫过期二维码。
 * 只在 App 内加载 https 的小米账号页面；登录完成后由后台 pollLogin 自动收取凭据并关闭。
 */
public class MiLoginActivity extends Activity {
    private static WeakReference<MiLoginActivity> current;
    private WebView webView;

    public static void finishCurrent() {
        try {
            MiLoginActivity a = current == null ? null : current.get();
            if (a != null && !a.isFinishing()) a.runOnUiThread(new Runnable() { public void run() {
                MiLoginActivity b = current == null ? null : current.get();
                if (b != null && !b.isFinishing()) b.finish();
            }});
        } catch (Throwable ignored) {}
    }

    @SuppressLint("SetJavaScriptEnabled")
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        current = new WeakReference<MiLoginActivity>(this);
        String url = getIntent() == null ? null : getIntent().getStringExtra("url");
        if (url == null || !url.startsWith("https://")) { finish(); return; }

        Window w = getWindow();
        w.setStatusBarColor(Color.parseColor("#0E1B20"));
        View decor = w.getDecorView();
        decor.setSystemUiVisibility(decor.getSystemUiVisibility() & ~View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR);

        int pad = dp(14);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Color.WHITE);

        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setBackgroundColor(Color.parseColor("#0E1B20"));
        bar.setPadding(pad, dp(8), pad, dp(8));

        TextView title = new TextView(this);
        title.setText("小米账号登录");
        title.setTextColor(Color.WHITE);
        title.setTextSize(17);
        title.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams tp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        bar.addView(title, tp);

        TextView close = new TextView(this);
        close.setText("关闭");
        close.setTextColor(Color.parseColor("#7DE3C6"));
        close.setTextSize(16);
        close.setPadding(dp(16), dp(8), dp(4), dp(8));
        close.setOnClickListener(new View.OnClickListener() { public void onClick(View v) { finish(); } });
        bar.addView(close);
        root.addView(bar, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        final ProgressBar pb = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        pb.setMax(100);
        root.addView(pb, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(3)));

        webView = new WebView(this);
        root.addView(webView, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        setContentView(root);

        WebSettings s = webView.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setDatabaseEnabled(true);
        s.setLoadWithOverviewMode(true);
        s.setUseWideViewPort(true);
        s.setSupportZoom(false);
        s.setAllowFileAccess(false);
        s.setAllowContentAccess(false);
        s.setSavePassword(false);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            s.setMixedContentMode(WebSettings.MIXED_CONTENT_NEVER_ALLOW);
            CookieManager.getInstance().setAcceptThirdPartyCookies(webView, true);
        }
        CookieManager.getInstance().setAcceptCookie(true);

        webView.setWebChromeClient(new WebChromeClient() {
            @Override public void onProgressChanged(WebView view, int newProgress) {
                pb.setProgress(newProgress);
                pb.setVisibility(newProgress >= 100 ? View.GONE : View.VISIBLE);
            }
        });
        webView.setWebViewClient(new WebViewClient() {
            @Override public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                String u = request == null || request.getUrl() == null ? "" : request.getUrl().toString();
                return blockNonHttps(u);
            }
            @Override public boolean shouldOverrideUrlLoading(WebView view, String u) {
                return blockNonHttps(u);
            }
            @Override public void onPageFinished(WebView view, String u) {
                super.onPageFinished(view, u);
                // 登录完成后小米会跳到 STS 或 longPolling/login；给页面 3 秒完成握手，随后自动关闭
                if (u != null && (u.contains("account.xiaomi.com/sts") || u.contains("ak.account.xiaomi.com/longPolling/login"))) {
                    new Handler(Looper.getMainLooper()).postDelayed(new Runnable() { public void run() {
                        MiLoginActivity a = current == null ? null : current.get();
                        if (a != null && !a.isFinishing()) a.finish();
                    }}, 3000);
                }
            }
        });
        webView.loadUrl(url);
    }

    private boolean blockNonHttps(String u) {
        if (u == null || u.startsWith("https://") || u.startsWith("about:")) return false;
        return true;
    }

    private int dp(int v) { return Math.round(v * getResources().getDisplayMetrics().density); }

    @Override
    public void onBackPressed() {
        if (webView != null && webView.canGoBack()) webView.goBack();
        else super.onBackPressed();
    }

    @Override
    protected void onDestroy() {
        try {
            if (webView != null) {
                webView.stopLoading();
                webView.setWebChromeClient(null);
                webView.setWebViewClient(new WebViewClient());
                webView.destroy();
                webView = null;
            }
        } catch (Throwable ignored) {}
        MiLoginActivity a = current == null ? null : current.get();
        if (a == this) current = null;
        super.onDestroy();
    }
}